package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.node.DoubleNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EndHoldTest {
    @Test void aRealEndpointMustBeWithdrawnBeforeRecoveryAndEachTimerIsConsumedOnce() {
        var hold=new EndHold(true);
        assertFalse(hold.begin(1280,DoubleNode.valueOf(.95),true));
        assertFalse(hold.recover("silent",2240,580));
        hold.reopen(1360);
        assertTrue(hold.awaitingRecovery());
        assertFalse(hold.recover("silent",1600,1360));
        assertFalse(hold.recover("silent",1920,1360));
        assertFalse(hold.recover("silent",2240,1360));
        assertTrue(hold.recover("silent",2560,1360));
        assertFalse(hold.recover("silent",2880,1360));
        hold.reopen(2960);
        assertFalse(hold.recover("speak",3200,2960));
        assertFalse(hold.recover("silent",3840,2960));
        assertTrue(hold.recover("silent",4160,2960));
    }

    @Test void releasingTheProbabilityHoldDoesNotLoseTheRealEndpoint() {
        var hold=new EndHold(true);
        assertTrue(hold.begin(640,DoubleNode.valueOf(.78),true));
        assertTrue(hold.release(960));
        hold.reopen(1120);
        assertFalse(hold.recover("silent",1920,1120));
        assertTrue(hold.recover("silent",2240,1120));
    }

    @Test void neitherUnconfirmedPausesNorTimeoutsOrResetsArmANewTimer() {
        var hold=new EndHold(true);
        hold.reopen(320);
        assertFalse(hold.awaitingRecovery());
        assertFalse(hold.begin(640,DoubleNode.valueOf(.95),false));
        hold.reopen(700);
        assertFalse(hold.recover("silent",1920,700));
        hold.begin(2240,DoubleNode.valueOf(.95),true);
        hold.reopen(2360);
        hold.reset();
        hold.reopen(2560);
        assertFalse(hold.recover("silent",3520,2560));
    }
}
