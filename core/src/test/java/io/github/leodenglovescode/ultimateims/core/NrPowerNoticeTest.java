package io.github.leodenglovescode.ultimateims.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** 覆盖只见省电状态、真实电源限制和切换/充电后的过期观测。 */
public final class NrPowerNoticeTest {
    private static final long NR = 1L << 19;
    @Test public void saverWithoutReadableMaskIsOnlyPossible() {
        assertEquals(NrPowerNotice.State.POSSIBLE_BATTERY_SAVER,NrPowerNotice.assess(true,null));
    }
    @Test public void saverDoesNotImplyNrRestrictionWhenMaskAllowsIt() {
        assertEquals(NrPowerNotice.State.NONE,NrPowerNotice.assess(true,NR));
    }
    @Test public void saverWithExcludedNrHasConfirmedRestriction() {
        assertEquals(NrPowerNotice.State.RESTRICTED_WITH_BATTERY_SAVER,NrPowerNotice.assess(true,0L));
    }
    @Test public void otherPowerRestrictionsAreNotAttributedToBatterySaver() {
        assertEquals(NrPowerNotice.State.RESTRICTED_BY_POWER_POLICY,NrPowerNotice.assess(false,0L));
    }
    @Test public void noSaverAndNoRestrictionNeedsNoNotice() {
        assertEquals(NrPowerNotice.State.NONE,NrPowerNotice.assess(false,NR));
        assertEquals(NrPowerNotice.State.NONE,NrPowerNotice.assess(false,null));
    }
    @Test public void oldBlockedMaskCannotRemainAfterPowerTransition() {
        Long stale=NrPowerNotice.freshMask(0L,99,100,false);
        assertNull(stale);
        assertEquals(NrPowerNotice.State.NONE,NrPowerNotice.assess(false,stale));
    }
    @Test public void oldAllowedMaskCannotHideWarningAfterSaverStarts() {
        Long stale=NrPowerNotice.freshMask(NR,99,100,false);
        assertEquals(NrPowerNotice.State.POSSIBLE_BATTERY_SAVER,NrPowerNotice.assess(true,stale));
    }
    @Test public void missingTimingOrInFlightReadsStayUnknown() {
        assertNull(NrPowerNotice.freshMask(NR,0,0,false));
        assertNull(NrPowerNotice.freshMask(NR,101,100,true));
        assertNull(NrPowerNotice.freshMask(null,101,100,false));
    }
    @Test public void completedReadAfterTransitionCanResolveWarning() {
        Long current=NrPowerNotice.freshMask(NR,101,100,false);
        assertEquals(Long.valueOf(NR),current);
        assertEquals(NrPowerNotice.State.NONE,NrPowerNotice.assess(true,current));
    }
}
