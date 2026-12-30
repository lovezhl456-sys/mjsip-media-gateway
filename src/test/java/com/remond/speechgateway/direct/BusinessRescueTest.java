package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;
import com.remond.speechgateway.domain.SpeechStatus;
import org.junit.jupiter.api.Test;

class BusinessRescueTest {
    private final SpeechStatus gone=SpeechStatus.unavailable("managed_business_lost");

    @Test void keepTheHumanBridgeAndAllowBoundedRequeue() {
        var rescue=new BusinessRescue();
        assertFalse(rescue.expired(SpeechStatus.READY,0,false));
        assertFalse(rescue.lost());
        assertFalse(rescue.expired(gone,2,true));
        assertTrue(rescue.lost());
        assertFalse(rescue.expired(gone,BusinessRescue.GRACE*5,true));
        assertFalse(rescue.expired(gone,BusinessRescue.GRACE*6-1,false));
        assertTrue(rescue.expired(gone,BusinessRescue.GRACE*6,false));
    }

    @Test void udpFailureBeforeSupervisorConfirmationDoesNotPrematurelyEndAConnectedCall() {
        var media=SpeechStatus.unavailable("active_call_media");
        var rescue=new BusinessRescue();
        assertFalse(rescue.expired(media,0,false));
        assertFalse(rescue.expired(media,BusinessRescue.CONFIRM-1,false));
        assertFalse(rescue.lost());
        assertFalse(rescue.expired(gone,BusinessRescue.CONFIRM,false));
        assertTrue(rescue.lost());
        var unrelated=new BusinessRescue();
        assertFalse(unrelated.expired(media,0,true));
        assertTrue(unrelated.expired(media,BusinessRescue.CONFIRM,true));
        assertFalse(unrelated.lost());
        var hangup=new BusinessRescue();
        assertFalse(hangup.expired(media,0,true));
        assertTrue(hangup.expired(SpeechStatus.unavailable("active_call_hangup"),1,true));
    }

    @Test void alreadyPairedStandbyWaitsForTheSameRetirementInsteadOfEndingTheCall() {
        var mirror=SpeechStatus.unavailable("active_call_standby_lost");
        for (boolean assisting:new boolean[]{false,true}) {
            var rescue=new BusinessRescue();
            assertFalse(rescue.expired(mirror,0,assisting));
            assertFalse(rescue.expired(mirror,BusinessRescue.CONFIRM-1,assisting));
            assertFalse(rescue.lost());
            assertFalse(rescue.expired(gone,BusinessRescue.CONFIRM,assisting));
            assertTrue(rescue.lost());
            assertEquals(!assisting,rescue.expired(gone,BusinessRescue.CONFIRM+BusinessRescue.GRACE,assisting));
        }
    }

    @Test void lostStandbyCannotExtendGraceWithoutConfirmedBusinessExit() {
        var mirror=SpeechStatus.unavailable("active_call_standby_lost");
        var rescue=new BusinessRescue();
        assertFalse(rescue.expired(mirror,0,true));
        assertTrue(rescue.expired(mirror,BusinessRescue.CONFIRM,true));
        assertFalse(rescue.lost());
        var cancelled=new BusinessRescue();
        assertFalse(cancelled.expired(mirror,0,false));
        assertTrue(cancelled.expired(SpeechStatus.unavailable("active_call_hangup"),3,false));
    }

    @Test void normalHangupOrARejectedConnectionNeverCountsAsFailureOfTheManagedProcess() {
        for (String cause:new String[]{"active_call_hangup","active_call_offline","pair_unavailable"}) {
            var rescue=new BusinessRescue();
            assertTrue(rescue.expired(SpeechStatus.unavailable(cause),0,true));
            assertFalse(rescue.lost());
        }
        var rescue=new BusinessRescue();
        assertFalse(rescue.expired(gone,0,false));
        assertTrue(rescue.expired(gone,BusinessRescue.GRACE,false));
    }
}
