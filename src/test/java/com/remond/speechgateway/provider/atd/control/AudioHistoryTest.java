package com.remond.speechgateway.provider.atd.control;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AudioHistoryTest {
    private final AudioHistory audio = new AudioHistory();

    private static byte[] frame(int level) {
        ByteBuffer buffer = ByteBuffer.allocate(AudioHistory.FRAME).order(ByteOrder.LITTLE_ENDIAN);
        while (buffer.hasRemaining()) buffer.putShort((short) level);
        return buffer.array();
    }

    private static int sample(byte[] pcm, int frameIndex) {
        return ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(frameIndex * AudioHistory.FRAME);
    }

    private byte[] measurement(int before,int pause,int ramp,int after) {
        var window=new AudioHistory();
        for (int i=0;i<before;i++) window.append(frame(400));
        for (int i=0;i<pause;i++) window.append(frame(55));
        for (int i=0;i<ramp;i++) window.append(frame(86));
        for (int i=0;i<after;i++) window.append(frame(115));
        window.append(frame(0));
        return AudioHistory.measurementTail(window.slice(0,window.now(),false,true));
    }

    @Test void measurementUsesTheLastTurnOnsetWithEightFramesOfContextAndTrimsSilence() {
        byte[] tail=measurement(3,21,1,15);
        assertEquals((8+15)*AudioHistory.FRAME,tail.length);
        assertEquals(55,sample(tail,0));
        assertEquals(86,sample(tail,7));
        assertEquals(115,sample(tail,8));
        assertEquals(115,sample(tail,22));
        assertEquals((8+150)*AudioHistory.FRAME,measurement(3,21,0,150).length);
    }

    @Test void measurementNeedsSpeechOnBothSidesAndARealPauseFollowedByOneShortPhrase() {
        assertNull(measurement(2,21,0,15));
        assertNull(measurement(3,20,0,15));
        assertNull(measurement(3,21,20,2));
        assertNull(measurement(3,21,0,14));
        assertNull(measurement(3,21,0,151));
        assertNull(measurement(3,21,9,15));
    }

    @Test void checksBoundariesAndSignedLevelBeforeAdvancingTheClock() {
        for (int bytes : new int[]{0, 320, 639, 641, 1280})
            assertThrows(IllegalArgumentException.class, () -> audio.append(new byte[bytes]));
        assertEquals(0, audio.now());
        assertEquals(32768, audio.append(frame(Short.MIN_VALUE)));
        assertEquals(20, audio.now());
        assertEquals(0, audio.slice(20, 20, false, false).length);
        for (int[] range : new int[][]{{-20, 20}, {1, 20}, {0, 19}, {20, 0}, {0, 40}})
            assertThrows(IllegalArgumentException.class, () -> audio.slice(range[0], range[1], false, false));
    }

    @Test void trimsOnlyTheChosenWindowsTailAndPreservesTheNextUtterance() {
        audio.append(frame(-56));
        audio.append(frame(55));
        audio.append(frame(12));
        audio.append(frame(1000));
        assertArrayEquals(frame(-56), audio.slice(0, 60, false, false));
        assertEquals(2 * AudioHistory.FRAME, audio.slice(0, 60, true, false).length);
        assertEquals(3 * AudioHistory.FRAME, audio.slice(0, 60, false, true).length);
        assertEquals(0, audio.slice(20, 60, false, false).length);
        assertArrayEquals(frame(1000), audio.slice(60, 80, false, false));
    }

    @Test void weakNormalizationRequiresFiveAudibleFramesAndLeavesInputUnchanged() {
        for (int i = 0; i < 5; i++) audio.append(frame(-100));
        assertEquals(-100, sample(audio.slice(0, 80, true, false), 0));
        assertEquals(-2400, sample(audio.slice(0, 100, true, false), 0));
        assertEquals(-100, sample(audio.slice(0, 100, false, false), 0));
        audio.append(frame(197));
        assertEquals(-100, sample(audio.slice(0, 120, true, false), 0));
        assertEquals(120, audio.now());
    }

    @Test void briefWeakWindowKeepsOneHundredMsOfNoiseBeforeOnsetAndLimitsGain() {
        for (int i = 0; i < 10; i++) audio.append(frame(10));
        audio.append(frame(800));
        byte[] brief = audio.slice(0, 220, true, true);
        assertEquals(6 * AudioHistory.FRAME, brief.length);
        assertEquals(100, sample(brief, 0));
        assertEquals(8000, sample(brief, 5));
        assertEquals(800, sample(audio.slice(0, 220, false, true), 10));
        assertEquals(10, sample(audio.slice(0, 200, true, true), 0));
    }

    @Test void limitsDurationIndependentlyOfTheDetectorLagAndPreservesWrapOrder() {
        byte[] tone = frame(70);
        audio.append(frame(71));
        for (int i = 1; i < 4660; i++) audio.append(tone);
        assertEquals(71, sample(audio.slice(0, 90_000, false, false), 0));
        assertThrows(IllegalArgumentException.class, () -> audio.slice(0, 90_020, false, false));
        audio.append(frame(72));
        assertThrows(IllegalArgumentException.class, () -> audio.slice(0, 20, false, false));
        assertArrayEquals(tone, audio.slice(20, 40, false, false));
        byte[] wrapped = audio.slice(93_180, 93_220, false, false);
        assertEquals(70, sample(wrapped, 0));
        assertEquals(72, sample(wrapped, 1));
    }
}
