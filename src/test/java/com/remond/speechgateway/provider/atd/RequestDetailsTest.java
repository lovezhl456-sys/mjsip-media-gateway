package com.remond.speechgateway.provider.atd;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RequestDetailsTest {
    private static String change(String text) {
        return RequestDetails.of(text,false,TurnIntent.NORMAL).correction();
    }

    @Test void onlyBindExplicitSameUnitCorrections() {
        assertEquals("pasta = three bag",change("five bags of pasta. Wait, three bags and two cans of soda."));
        assertEquals("black tea = two box",change("One box of black tea, actually two boxes please."));
        assertEquals("牛奶 = 两瓶",change("四瓶牛奶，不对，两瓶。"));
        assertEquals("",change("Five bags of pasta and three bags of pasta."));
        assertEquals("",change("Five bags of pasta, wait, three bags of rice."));
        assertEquals("",change("Five bags of pasta, wait, three boxes."));
        assertEquals("",change("Five bags of pasta, wait, three bags or four?"));
        assertEquals("",change("I don't need two cups of tea, wait three cups."));
        assertEquals("",change("Two bags of candy, wait three bags and four boxes of tea, wait five boxes."));
        assertEquals("",change("三袋坚果，改为两袋糖"));
    }

    @Test void noTransactionAndNoCarryAfterSwitchOrCancel() {
        var order=TaskState.empty().propose("I'd like to order something to take away.",TurnIntent.NORMAL,1);
        assertTrue(order.next().pickup());
        var when=order.next().propose("At eleven, please",TurnIntent.NORMAL,2);
        assertTrue((boolean)when.facts().get("pickup"));
        assertFalse(when.next().booking());
        assertFalse(when.next().propose("Never mind",TurnIntent.CANCEL,3).next().pickup());
        assertFalse(when.next().propose("Let's talk sports",TurnIntent.SWITCH,3).next().pickup());
        assertFalse(TaskState.empty().pickup());
        assertFalse(RequestDetails.of("In order to pick up a lost phone.",false,TurnIntent.NORMAL).pickup());
    }
}
