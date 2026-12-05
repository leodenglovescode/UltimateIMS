package io.github.leodenglovescode.ultimateims.core;

/** 提示区分省电开关和逐卡 NR 电源掩码；旧读数不能冒充当前限制。 */
public final class NrPowerNotice {
    public enum State { NONE, POSSIBLE_BATTERY_SAVER, RESTRICTED_WITH_BATTERY_SAVER, RESTRICTED_BY_POWER_POLICY }
    public static State assess(boolean batterySaver, Long powerMask) {
        if (powerMask != null && (powerMask & (1L << 19)) == 0)
            return batterySaver ? State.RESTRICTED_WITH_BATTERY_SAVER : State.RESTRICTED_BY_POWER_POLICY;
        if (batterySaver && powerMask == null) return State.POSSIBLE_BATTERY_SAVER;
        return State.NONE;
    }
    /** 两个时间戳必须来自同次开机的 elapsedRealtime；缺失、旧读数或读取中都视为未知。 */
    public static Long freshMask(Long mask, long readStartedElapsed, long invalidatedElapsed, boolean reading) {
        return !reading && readStartedElapsed > 0 && readStartedElapsed >= invalidatedElapsed ? mask : null;
    }
    private NrPowerNotice() { }
}
