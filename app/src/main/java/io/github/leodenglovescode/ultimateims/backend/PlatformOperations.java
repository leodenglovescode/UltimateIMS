package io.github.leodenglovescode.ultimateims.backend;

import android.content.Context;
import android.os.*;
import android.provider.Settings;
import android.telephony.*;
import android.telephony.ims.*;
import android.telephony.ims.feature.MmTelFeature;
import io.github.leodenglovescode.ultimateims.core.*;
import java.util.*;
import java.util.concurrent.*;

/** 所有实际框架写入均在应用 UID 的隔离 broker 进程中，依靠短时明确委托。 */
public final class PlatformOperations {
    private final Context context;
    interface IdentityReader { String read(int subscription) throws Exception; }
    private final IdentityReader identityReader;
    PlatformOperations(Context context, IdentityReader identityReader) { this.context = context; this.identityReader = identityReader; }
    public Bundle execute(int operation, Bundle args) {
        Bundle result = new Bundle();
        try {
            int sub = args.getInt("sub", -1);
            switch (operation) {
                case Protocol.SNAPSHOT -> result.putAll(snapshot());
                case Protocol.APN_READ, Protocol.APN_APPLY, Protocol.APN_RESTORE -> {
                    verifySim(sub,args.getString("expectedIccid"));
                    if (operation != Protocol.APN_READ) requireConfirmedIdle(sub,args);
                    result.putAll(new ApnOperations(context).execute(operation,sub,args));
                }
                case Protocol.IDENTITY -> result.putString("iccid", identity(sub));
                case Protocol.READ -> {
                    if (sub != -2) verifySim(sub, args.getString("expectedIccid"));
                    putRaw(result, read(sub, key(args)));
                }
                case Protocol.WRITE_CARRIER_BATCH -> writeCarrierBatch(sub,args);
                case Protocol.WRITE -> {
                    ConfigKey key = key(args);
                    RawValue value = new RawValue(RawValue.Kind.valueOf(args.getString("kind", "UNKNOWN")), args.getString("value", ""));
                    if ((sub == -2) != (key.scope == ConfigKey.Scope.DEVICE)) throw new SecurityException("Scope mismatch");
                    if (sub != -2) verifySim(sub, args.getString("expectedIccid"));
                    if (!args.getBoolean("restore", false)) key.validate(value, Build.VERSION.SDK_INT);
                    write(sub, key, value);
                    RawValue after = read(sub, key);
                    long deadline = android.os.SystemClock.elapsedRealtime() + 4000;
                    while (!after.equals(value) && android.os.SystemClock.elapsedRealtime() < deadline) { Thread.sleep(100); if (sub != -2) verifySim(sub,args.getString("expectedIccid")); after = read(sub,key); }
                    if (!after.equals(value)) throw new IllegalStateException("Readback mismatch");
                    putRaw(result, after);
                }
                case Protocol.RESET_CARRIER -> {
                    requireConfirmedIdle(sub, args);
                    override(sub, null);
                    result.putString("status", "Reset requested; override deletion cannot be independently verified");
                    result.putBoolean("verified", false);
                }
                case Protocol.RESTART_IMS -> {
                    requireConfirmedIdle(sub, args);
                    int slot = sim(sub).getSimSlotIndex();
                    Object telephony = PlatformMethods.service("phone", "com.android.internal.telephony.ITelephony");
                    PlatformMethods.resetIms(telephony,slot);
                    result.putBoolean("verified", false); result.putString("status", "IMS restart requested; registration must be observed separately");
                }
                default -> throw new IllegalArgumentException("Unsupported operation");
            }
            result.putBoolean("ok", true);
        } catch (Exception e) { result.putBoolean("ok", false); result.putString("error", ActionFailure.describe(e)); }
        return result;
    }
    private static void readFailure(String stage, Exception error) { android.util.Log.w("UltimateIMS", "Read[" + stage + "]: " + PlatformMethods.failure(error)); }
    private ConfigKey key(Bundle arguments) { return ConfigKey.valueOf(arguments.getString("key", "")); }
    // 权限在认证服务内短时委托；拒绝异常由操作边界捕获，不能据此推断值。
    @android.annotation.SuppressLint("MissingPermission")
    private SubscriptionInfo sim(int sub) {
        List<SubscriptionInfo> active = context.getSystemService(SubscriptionManager.class).getActiveSubscriptionInfoList();
        if (active != null) for (SubscriptionInfo info : active) if (info.getSubscriptionId() == sub) return info;
        throw new IllegalStateException("Subscription inactive or unreadable");
    }
    // 实际后端读取 ICCID；broker 不再把委托权限的应用读源当作另一种身份权限。
    private String identity(int sub) throws Exception {
        SubscriptionInfo selected = sim(sub);
        return VerifiedSimIdentity.choose(selected.getIccId(),identityReader.read(sub));
    }
    private void verifySim(int sub, String expected) throws Exception {
        String current = identity(sub);
        if (!VerifiedSimIdentity.canonical(expected).equals(VerifiedSimIdentity.canonical(current))) throw new SecurityException("SIM identity changed or unavailable");
    }
    private void requireConfirmedIdle(int sub, Bundle args) throws Exception {
        if (!args.getBoolean("confirmed")) throw new SecurityException("Explicit confirmation required");
        verifySim(sub, args.getString("expectedIccid"));
        if (context.getSystemService(TelephonyManager.class).getCallState() != TelephonyManager.CALL_STATE_IDLE) throw new IllegalStateException("A call is active; operation refused");
    }
    // 权限在认证服务内短时委托；拒绝异常由操作边界捕获，不能据此推断值。
    @android.annotation.SuppressLint("MissingPermission")
    private RawValue read(int sub, ConfigKey key) throws Exception {
        if (key.scope == ConfigKey.Scope.DEVICE) {
            if (sub != -2) throw new SecurityException("Device scope required");
            String value = Settings.Global.getString(context.getContentResolver(), key.platformName);
            return value == null ? RawValue.unset() : RawValue.string(value);
        }
        sim(sub);
        if (key.scope == ConfigKey.Scope.SUBSCRIPTION) {
            Object subscriptions = PlatformMethods.service("isub", "com.android.internal.telephony.ISub");
            String value = (String) PlatformMethods.invoke(subscriptions, "getSubscriptionProperty", String.class,
                    new Class<?>[]{int.class, String.class, String.class, String.class}, sub, key.platformName, context.getPackageName(), context.getAttributionTag());
            return value == null || value.isEmpty() ? RawValue.unset() : new RawValue(RawValue.Kind.INTEGER, value);
        }
        PersistableBundle config = context.getSystemService(CarrierConfigManager.class).getConfigForSubId(sub);
        if (config == null || !CarrierConfigManager.isConfigForIdentifiedCarrier(config) || !config.containsKey(key.platformName)) return RawValue.unknown();
        Object value = config.get(key.platformName);
        return switch (key.kind) {
            case BOOLEAN -> value instanceof Boolean v ? RawValue.bool(v) : RawValue.unknown();
            case INTEGER -> value instanceof Integer v ? RawValue.integer(v) : RawValue.unknown();
            case STRING -> value instanceof String v ? RawValue.string(v) : RawValue.unknown();
            case INTEGER_ARRAY -> value instanceof int[] v ? RawValue.integers(Arrays.stream(v).boxed().collect(java.util.stream.Collectors.toList())) : RawValue.unknown();
            default -> RawValue.unknown();
        };
    }
    private void write(int sub, ConfigKey key, RawValue value) throws Exception {
        if (value.kind() == RawValue.Kind.UNKNOWN) throw new IllegalArgumentException("Cannot write unknown value");
        if (key.scope == ConfigKey.Scope.DEVICE) {
            if (!Settings.Global.putString(context.getContentResolver(), key.platformName, value.kind() == RawValue.Kind.UNSET ? null : value.payload())) throw new IllegalStateException("SettingsProvider rejected write");
        } else if (key.scope == ConfigKey.Scope.SUBSCRIPTION) {
            if (value.kind() == RawValue.Kind.UNSET) throw new UnsupportedOperationException("Framework has no verified raw-unset subscription restoration on this build");
            Object subscriptions = PlatformMethods.service("isub", "com.android.internal.telephony.ISub");
            int setting = Integer.parseInt(value.payload());
            if (key == ConfigKey.VOIMS_OPT_IN) PlatformMethods.intField("android.telephony.ims.ProvisioningManager","KEY_VOIMS_OPT_IN_STATUS");
            if (key != ConfigKey.VOIMS_OPT_IN && setting >= 0) {
                Object phone = PlatformMethods.service("phone","com.android.internal.telephony.ITelephony");
                String setter = switch(key) {
                    case ADVANCED_CALLING_USER -> "setAdvancedCallingSettingEnabled";
                    case VT_USER -> "setVtSettingEnabled";
                    case WFC_USER -> "setVoWiFiSettingEnabled";
                    case WFC_USER_ROAMING -> "setVoWiFiRoamingSettingEnabled";
                    case CROSS_SIM_USER -> "setCrossSimCallingEnabled";
                    case WFC_USER_MODE -> "setVoWiFiModeSetting";
                    case WFC_USER_ROAMING_MODE -> "setVoWiFiRoamingModeSetting";
                    case VONR_USER -> "setVoNrEnabled";
                    default -> throw new IllegalArgumentException("Unsupported user setting");
                };
                if (key == ConfigKey.WFC_USER_MODE || key == ConfigKey.WFC_USER_ROAMING_MODE) PlatformMethods.invoke(phone,setter,void.class,new Class<?>[]{int.class,int.class},sub,setting);
                else if (key == ConfigKey.VONR_USER) {
                    int status = (int)PlatformMethods.invoke(phone,setter,int.class,new Class<?>[]{int.class,boolean.class},sub,setting==1);
                    if (status != 0) throw new IllegalStateException("VoNR user preference rejected");
                } else PlatformMethods.invoke(phone,setter,void.class,new Class<?>[]{int.class,boolean.class},sub,setting==1);
            } else PlatformMethods.setSubscriptionProperty(subscriptions,sub,key.platformName,value.payload());
            // 刷新 IMS 的 opt-in 通知；其他订阅字段依靠系统设置服务通知。
            if (key == ConfigKey.VOIMS_OPT_IN && !value.payload().equals("-1")) {
                Object phone = PlatformMethods.service("phone", "com.android.internal.telephony.ITelephony");
                int provisioningKey = PlatformMethods.intField("android.telephony.ims.ProvisioningManager", "KEY_VOIMS_OPT_IN_STATUS");
                int status = (int) PlatformMethods.invoke(phone, "setImsProvisioningInt", int.class, new Class<?>[]{int.class, int.class, int.class}, sub, provisioningKey, Integer.parseInt(value.payload()));
                if (status != 0) throw new IllegalStateException("IMS provisioning notification failed");
            }
        } else {
            if (value.kind() == RawValue.Kind.UNSET) throw new UnsupportedOperationException("Selective override deletion cannot be verified");
            PersistableBundle delta = new PersistableBundle();
            putCarrierValue(delta,key,value);
            override(sub, delta);
        }
    }
    private void writeCarrierBatch(int sub, Bundle args) throws Exception {
        if (sub < 0) throw new SecurityException("SIM scope required");
        verifySim(sub,args.getString("expectedIccid"));
        Bundle encoded = args.getBundle("values");
        if (encoded == null || encoded.isEmpty() || encoded.size() > ConfigKey.values().length) throw new IllegalArgumentException("Invalid carrier batch");
        Map<ConfigKey,RawValue> values = new EnumMap<>(ConfigKey.class);
        for (String name : encoded.keySet()) {
            ConfigKey key = ConfigKey.valueOf(name); Bundle raw = encoded.getBundle(name);
            if (raw == null) throw new IllegalArgumentException("Invalid carrier value");
            values.put(key,new RawValue(RawValue.Kind.valueOf(raw.getString("kind","UNKNOWN")),raw.getString("value","")));
        }
        values = CarrierWriteBatch.validate(values,Build.VERSION.SDK_INT,args.getBoolean("restore"),args.getBoolean("countryConfirmed"));
        boolean alreadyMatches = carrierMatches(sub,values);
        if (!alreadyMatches) {
            if (context.getSystemService(TelephonyManager.class).getCallState() != TelephonyManager.CALL_STATE_IDLE) throw new IllegalStateException("A call is active; operation refused");
            PersistableBundle delta = new PersistableBundle();
            for (var item : values.entrySet()) putCarrierValue(delta,item.getKey(),item.getValue());
            verifySim(sub,args.getString("expectedIccid"));
            // 所有目标同一次提交；服务端异步更新，API 返回不等于完成。
            override(sub,delta);
        }
        ConfigurationReadback.await(values,key -> read(sub,key),
                () -> verifySim(sub,args.getString("expectedIccid")),android.os.SystemClock::elapsedRealtime,Thread::sleep,4000);
    }
    private boolean carrierMatches(int sub, Map<ConfigKey,RawValue> values) throws Exception {
        for (var item : values.entrySet()) if (!item.getValue().equals(read(sub,item.getKey()))) return false;
        return true;
    }
    private static void putCarrierValue(PersistableBundle bundle, ConfigKey key, RawValue value) {
        switch (value.kind()) {
            case BOOLEAN -> bundle.putBoolean(key.platformName,Boolean.parseBoolean(value.payload()));
            case INTEGER -> bundle.putInt(key.platformName,Integer.parseInt(value.payload()));
            case STRING -> bundle.putString(key.platformName,value.payload());
            case INTEGER_ARRAY -> bundle.putIntArray(key.platformName,value.payload().isEmpty() ? new int[0] : Arrays.stream(value.payload().split(",")).mapToInt(Integer::parseInt).toArray());
            default -> throw new IllegalArgumentException("Unsupported carrier value");
        }
    }
    private void override(int sub, PersistableBundle delta) throws Exception {
        PlatformMethods.invoke(context.getSystemService(CarrierConfigManager.class), "overrideConfig", void.class,
                new Class<?>[]{int.class, PersistableBundle.class, boolean.class}, sub, delta, false);
    }
    static void putRaw(Bundle bundle, RawValue value) { bundle.putString("kind", value.kind().name()); bundle.putString("value", value.payload()); }
    // 权限在认证服务内短时委托；拒绝异常由操作边界捕获，不能据此推断值。
    @android.annotation.SuppressLint("MissingPermission")
    private Bundle snapshot() throws Exception {
        Bundle result = new Bundle();
        result.putLong("policyReadStartedElapsed",android.os.SystemClock.elapsedRealtime());
        ArrayList<Bundle> sims = new ArrayList<>();
        android.util.Log.i("UltimateIMS", "Read permissions: basic=" + (context.checkSelfPermission("android.permission.READ_PHONE_STATE") == android.content.pm.PackageManager.PERMISSION_GRANTED) + ", privileged=" + (context.checkSelfPermission("android.permission.READ_PRIVILEGED_PHONE_STATE") == android.content.pm.PackageManager.PERMISSION_GRANTED) + ", precise=" + (context.checkSelfPermission("android.permission.READ_PRECISE_PHONE_STATE") == android.content.pm.PackageManager.PERMISSION_GRANTED));
        SubscriptionManager manager = context.getSystemService(SubscriptionManager.class);
        List<SubscriptionInfo> active = manager.getActiveSubscriptionInfoList();
        if (active != null) for (SubscriptionInfo info : active) {
            Bundle item = new Bundle(); int sub = info.getSubscriptionId();
            item.putInt("sub", sub); item.putInt("slot", info.getSimSlotIndex()); item.putString("carrier", info.getCarrierName().toString());
            try { item.putString("iccid",identity(sub)); } catch (Exception e) { item.putString("identityError",ActionFailure.describe(e)); readFailure("sim-identity",e); } item.putBoolean("embedded", info.isEmbedded()); item.putBoolean("active", true);
            item.putBoolean("defaultData", sub == SubscriptionManager.getDefaultDataSubscriptionId());
            TelephonyManager phone = context.getSystemService(TelephonyManager.class).createForSubscriptionId(sub);
            item.putString("country", phone.getSimCountryIso());
            for (ConfigKey key : ConfigKey.values()) if (key.scope != ConfigKey.Scope.DEVICE) {
                Bundle value = new Bundle();
                try { putRaw(value, read(sub, key)); } catch (Exception e) { putRaw(value, RawValue.unknown()); }
                item.putBundle(key.name(), value);
            }
            for (String reason : List.of("USER", "POWER", "CARRIER")) {
                try {
                    int code = PlatformMethods.intField("android.telephony.TelephonyManager", "ALLOWED_NETWORK_TYPES_REASON_" + reason);
                    item.putLong("mask_" + reason, phone.getAllowedNetworkTypesForReason(code));
                } catch (Exception e) { readFailure("network-policy-" + reason, e); }
            }
            // 信号测量仅在本机诊断显示；分享报告白名单不包含这些字段。
            try {
                SignalStrength signal = phone.getSignalStrength();
                if (signal != null) {
                    List<CellSignalStrengthNr> nr = signal.getCellSignalStrengths(CellSignalStrengthNr.class);
                    if (!nr.isEmpty()) {
                        CellSignalStrengthNr value = nr.get(0);
                        if (value.getSsRsrp() != CellInfo.UNAVAILABLE) item.putInt("nrRsrpDbm",value.getSsRsrp());
                        if (value.getSsRsrp() != CellInfo.UNAVAILABLE) item.putInt("nrFrameworkLevel",value.getLevel());
                    }
                    List<CellSignalStrengthLte> lte = signal.getCellSignalStrengths(CellSignalStrengthLte.class);
                    if (!lte.isEmpty() && lte.get(0).getRsrp() != CellInfo.UNAVAILABLE) item.putInt("lteRsrpDbm",lte.get(0).getRsrp());
                }
            } catch (Exception e) { readFailure("signal-measurement",e); }
            try { item.putInt("dataRat", phone.getDataNetworkType()); item.putInt("voiceRat", phone.getVoiceNetworkType()); item.putInt("callState", phone.getCallState()); } catch (Exception e) { /* 未知。 */ }
            try {
                ServiceState state = (ServiceState) PlatformMethods.invoke(phone,"getServiceState",ServiceState.class,new Class<?>[]{int.class}, PlatformMethods.intField("android.telephony.TelephonyManager","INCLUDE_LOCATION_DATA_NONE"));
                if (state != null) {
                    int nrState = (int)PlatformMethods.invoke(state,"getNrState",int.class,new Class<?>[]{}); item.putInt("nrState",nrState);
                    int connected = PlatformMethods.intField("android.telephony.NetworkRegistrationInfo","NR_STATE_CONNECTED"); item.putBoolean("nrConnected",nrState == connected);
                    int domain = PlatformMethods.intField("android.telephony.NetworkRegistrationInfo","DOMAIN_PS");
                    Object ps = PlatformMethods.invoke(state,"getNetworkRegistrationInfo",NetworkRegistrationInfo.class,new Class<?>[]{int.class,int.class},domain,AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
                    if (ps != null) { item.putBoolean("psRegistered",(boolean)PlatformMethods.invoke(ps,"isNetworkRegistered",boolean.class,new Class<?>[]{})); item.putInt("psRat",(int)PlatformMethods.invoke(ps,"getAccessNetworkTechnology",int.class,new Class<?>[]{})); }
                }
            } catch (Exception e) { readFailure("radio-registration", e); }
            class DisplayObservation extends TelephonyCallback implements TelephonyCallback.DisplayInfoListener {
                final CountDownLatch event = new CountDownLatch(1); volatile TelephonyDisplayInfo display;
                @Override public void onDisplayInfoChanged(TelephonyDisplayInfo value) { display = value; event.countDown(); }
            }
            DisplayObservation display = new DisplayObservation();
            try { phone.registerTelephonyCallback(Runnable::run,display); if (display.event.await(1000,TimeUnit.MILLISECONDS) && display.display != null) { item.putInt("displayBaseRat",display.display.getNetworkType()); item.putInt("displayOverride",display.display.getOverrideNetworkType()); } }
            catch (Exception e) { /* 展示回调不可读就未知，不从配置生成观测。 */ }
            finally { try { phone.unregisterTelephonyCallback(display); } catch (Exception e) { /* 权限撤销时保留未知。 */ } }
            ims(sub, item); sims.add(item);
        }
        result.putParcelableArrayList("sims", sims);
        result.putLong("observedAt",System.currentTimeMillis());
        Bundle portal = new Bundle();
        for (ConfigKey key : List.of(ConfigKey.PORTAL_HTTP,ConfigKey.PORTAL_HTTPS)) {
            Bundle value = new Bundle(); try { putRaw(value,read(-2,key)); } catch (Exception e) { putRaw(value,RawValue.unknown()); } portal.putBundle(key.name(),value);
        }
        result.putBundle("portal",portal);
        try {
            Object all = PlatformMethods.invoke(manager, "getAllSubscriptionInfoList", List.class, new Class<?>[]{});
            ArrayList<Bundle> inactive = new ArrayList<>();
            for (Object entry : (List<?>) all) if (entry instanceof SubscriptionInfo info && (active == null || active.stream().noneMatch(s -> s.getSubscriptionId() == info.getSubscriptionId()))) {
                Bundle item = new Bundle(); item.putInt("sub", info.getSubscriptionId()); item.putString("carrier", info.getCarrierName().toString()); item.putBoolean("embedded", info.isEmbedded()); inactive.add(item);
            }
            result.putParcelableArrayList("inactive", inactive);
        } catch (Exception e) { /* 不从活动列表推断非活动订阅状态。 */ }
        return result;
    }
    // 权限在认证服务内短时委托；拒绝异常由操作边界捕获，不能据此推断值。
    @android.annotation.SuppressLint("MissingPermission")
    private void ims(int sub, Bundle item) {
        Object phone = null;
        try { phone = PlatformMethods.service("phone", "com.android.internal.telephony.ITelephony"); }
        catch (Exception e) { readFailure("ims-service",e); }
        if (phone != null) {
            try { item.putBoolean("imsRegistered", (boolean) PlatformMethods.invoke(phone,"isImsRegistered",boolean.class,new Class<?>[]{int.class},sub)); }
            catch (Exception e) { readFailure("ims-registration-legacy",e); }
            try {
                int nr = PlatformMethods.intField("android.telephony.ims.stub.ImsRegistrationImplBase","REGISTRATION_TECH_NR");
                item.putBoolean("voiceOverNrCapable",(boolean)PlatformMethods.invoke(phone,"isCapable",boolean.class,new Class<?>[]{int.class,int.class,int.class},sub,MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VOICE,nr));
                item.putBoolean("voiceOverNrAvailable",(boolean)PlatformMethods.invoke(phone,"isAvailable",boolean.class,new Class<?>[]{int.class,int.class,int.class},sub,MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VOICE,nr));
            } catch (Exception e) { readFailure("vonr-capability",e); }
        }
        ImsMmTelManager ims;
        try { ims = context.getSystemService(android.telephony.ims.ImsManager.class).getImsMmTelManager(sub); }
        catch (Exception e) { readFailure("ims-manager",e); return; }
        // 公共异步状态、传输类型和能力互不阻塞；旧隐藏方法失败不能抹掉其余观测。
        try {
            CountDownLatch stateReceived = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(-1);
            ims.getRegistrationState(Runnable::run,value -> { state.set(value); stateReceived.countDown(); });
            if (stateReceived.await(1200,TimeUnit.MILLISECONDS) && state.get() != -1) item.putBoolean("imsRegistered",state.get() == RegistrationManager.REGISTRATION_STATE_REGISTERED);
        } catch (Exception e) { readFailure("ims-registration-state",e); }
        try {
            CountDownLatch registrationReceived = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger technology = new java.util.concurrent.atomic.AtomicInteger(Integer.MIN_VALUE);
            RegistrationManager.RegistrationCallback registration = new RegistrationManager.RegistrationCallback() {
                @Override public void onRegistered(ImsRegistrationAttributes attributes) {
                    try { technology.set((int)PlatformMethods.invoke(attributes,"getRegistrationTechnology",int.class,new Class<?>[]{})); }
                    catch (Exception e) { readFailure("ims-registration-technology",e); }
                    registrationReceived.countDown();
                }
                @Override public void onUnregistered(ImsReasonInfo reason) { registrationReceived.countDown(); }
            };
            ims.registerImsRegistrationCallback(Runnable::run,registration);
            try { if (registrationReceived.await(1200,TimeUnit.MILLISECONDS) && technology.get() != Integer.MIN_VALUE) item.putInt("imsRegistrationTech",technology.get()); }
            finally { ims.unregisterImsRegistrationCallback(registration); }
        } catch (Exception e) { readFailure("ims-registration-callback",e); }
        try {
            CountDownLatch received = new CountDownLatch(1);
            ImsMmTelManager.CapabilityCallback callback = new ImsMmTelManager.CapabilityCallback() {
                @Override public void onCapabilitiesStatusChanged(MmTelFeature.MmTelCapabilities caps) {
                    synchronized(item) { item.putBoolean("voice",caps.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VOICE)); item.putBoolean("video",caps.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_VIDEO)); item.putBoolean("ut",caps.isCapable(MmTelFeature.MmTelCapabilities.CAPABILITY_TYPE_UT)); }
                    received.countDown();
                }
            };
            ims.registerMmTelCapabilityCallback(Runnable::run,callback);
            try { received.await(1200,TimeUnit.MILLISECONDS); } finally { ims.unregisterMmTelCapabilityCallback(callback); }
        } catch (Exception e) { readFailure("ims-capability-callback",e); }
        try {
            CountDownLatch received = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger transport = new java.util.concurrent.atomic.AtomicInteger(-1);
            ims.getRegistrationTransportType(Runnable::run,value -> { transport.set(value); received.countDown(); });
            if (received.await(1200,TimeUnit.MILLISECONDS) && transport.get() != -1) item.putInt("imsTransport",transport.get());
        } catch (Exception e) { readFailure("ims-transport",e); }
    }
}
