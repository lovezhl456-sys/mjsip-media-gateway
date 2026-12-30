package com.remond.speechgateway.provider.streaming;

import static com.remond.speechgateway.provider.streaming.OrderLookup.Outcome.FOUND;
import static com.remond.speechgateway.provider.streaming.OrderLookup.Outcome.INVALID_LENGTH;
import static com.remond.speechgateway.provider.streaming.OrderLookup.Outcome.NOT_FOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class OrderLookupTest {
    private final OrderLookup lookup = new OrderLookup();

    @Test
    void supportsSixAndThirteenKeypadDigitsAndResetsAfterSubmission() {
        assertEquals(FOUND, send("907042").outcome());
        assertEquals(FOUND, send("2026111907042").outcome());
        assertEquals(NOT_FOUND, send("0000000907042").outcome());
        assertEquals(INVALID_LENGTH, send("00123").outcome());
        assertEquals(INVALID_LENGTH, send("20261119070421").outcome());
        assertNull(lookup.key("#"));
    }

    @Test
    void starClearsAndVoiceDoesNotCompleteAnUnsubmittedKeypadEntry() {
        assertNull(lookup.key("1"));
        assertNull(lookup.spoken("九零七零四二"));
        assertNull(lookup.key("*"));
        assertEquals(FOUND, lookup.spoken("订单号后六位是九零七零四二。").outcome());
        assertEquals(FOUND, send("907042").outcome());
    }

    @Test
    void acceptsSpokenDigitsAndRejectsUnknownOrAmbiguousInput() {
        assertEquals(FOUND, lookup.spoken("我的订单号是２０２６，一一一九，零七零四两").outcome());
        assertEquals(FOUND, lookup.spoken("后6位是 907042").outcome());
        assertEquals(NOT_FOUND, lookup.spoken("零零零零零零").outcome());
        assertEquals(INVALID_LENGTH, lookup.spoken("一二三").outcome());
        assertEquals(INVALID_LENGTH, lookup.spoken("123456 或 907042").outcome());
    }

    private OrderLookup.Result send(String digits) {
        for (int i = 0; i < digits.length(); i++) {
            assertNull(lookup.key(digits.substring(i, i + 1)));
        }
        return lookup.key("#");
    }
}
