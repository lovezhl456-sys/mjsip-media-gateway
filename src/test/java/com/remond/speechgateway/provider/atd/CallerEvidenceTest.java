package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.audio.SpeechActivity;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CallerEvidenceTest extends OverlapCallFixture {
    boolean vad=true;
    @Override public boolean checkAddress() { return true; }
    @Override public boolean vadSupportsPause() { return vad; }
    @Override public Addressee.Target target(String text) {
        return Addressee.infer(text,"想买个帐篷","双人帐篷更方便",false);
    }

    @Test void edgesPreserveTheFirstPacketAndSuppressIsolatedPulses() {
        List<String> notes=new ArrayList<>();
        var vad=new SpeechActivity((kind,pos,ns,id)->notes.add(kind+":"+pos+":"+ns+":"+id));
        assertFalse(vad.frame(true,20,1,0));
        assertFalse(vad.frame(false,40,2,0));
        assertFalse(vad.frame(true,60,3,0));
        assertTrue(vad.frame(true,80,4,1));
        assertTrue(vad.frame(false,100,5,1));
        assertTrue(vad.frame(true,120,6,1));
        assertTrue(vad.frame(false,140,7,1));
        assertTrue(vad.frame(false,160,8,2));
        assertFalse(vad.frame(false,180,9,2));
        assertEquals(List.of("vad_start:40:3:1","vad_end:120:7:1"),notes);
        for(int i=0;i<300;i++) for(int j=0;j<5;j++) vad.frame(j<2,200+i*100+j*20,10,3);
        assertEquals(257,notes.size());
        assertTrue(notes.getLast().startsWith("vad_limit:"));
    }

    @Test void speakerNeedsDurationAndCurrentWindowAndCannotOutliveHandoff() {
        var tasks=new ArrayList<CompletableFuture<Double>>();
        var voice=new SpeakerWindow((ref,clip)->{
            assertTrue(ref.length>=51200 && clip.length>=25600);
            var result=new CompletableFuture<Double>();
            tasks.add(result);
            return result;
        },Runnable::run,this::trace);
        byte[] pcm=new byte[640];
        voice.begin(1,true);
        for(int i=1;i<=80;i++) voice.frame(pcm,i*20,true,false);
        voice.finish(1);
        voice.commit(1,true);
        assertEquals(List.of("speaker_reference"),events);
        voice.begin(2,false);
        for(int i=1;i<=39;i++) voice.frame(pcm,2000+i*20,true,false);
        assertTrue(tasks.isEmpty());
        voice.frame(pcm,2800,true,false);
        voice.finish(2);
        assertTrue(tasks.getFirst().isCancelled());
        voice.begin(3,false);
        for(int i=1;i<=40;i++) voice.frame(pcm,3000+i*20,true,false);
        tasks.getLast().complete(.08);
        assertTrue(voice.other(3800));
        assertFalse(voice.other(4500));
        voice.handoff();
        assertFalse(voice.other(4000));
        voice.begin(4,true);
        for(int i=1;i<=90;i++) voice.frame(pcm,5000+i*20,true,false);
        assertEquals(2,tasks.size());
        voice.close();
        voice.close();
    }

    @Test void preventRoomCommandsButAcceptCorrectionAndDiscussionOfOtherPeople() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,420);
        assertTrue(f.shortAsr("小张帮我把纸箱放到窗台上",420,440));
        String aside=f.resolveShort("request","小张帮我把纸箱放到窗台上",420,440);
        assertEquals("aside",aside);
        f.hint(aside,420);
        assertFalse(f.shouldTake(true,"小张帮我把纸箱放到窗台上",420,440));
        assertEquals(Addressee.Target.ASSISTANT,f.recipient("我问的是三个人住多大合适",600));
        assertFalse(f.protectedSpeech());
        assertNotEquals(Addressee.Target.BYSTANDER,target("小张的帐篷怎么选"));
        assertEquals(Addressee.Target.ASSISTANT,target("那双人帐篷呢"));
        assertEquals(Addressee.Target.ASSISTANT,target("三个人住多大比较好。"));
        assertEquals(Addressee.Target.UNKNOWN,target("小王帮"));
        assertEquals(Addressee.Target.BYSTANDER,target("老李，给我把行李拿来"));
        assertEquals(Addressee.Target.ASSISTANT,target("小王说的那个行李箱多少钱？"));
        assertEquals(Addressee.Target.ASSISTANT,Addressee.infer("等一下","","",true));
        assertEquals(Addressee.Target.BYSTANDER,Addressee.infer("把箱子拿过来","","",true));
        assertEquals(Addressee.Target.UNKNOWN,Addressee.infer("把箱子拿过来","","",false));
        assertEquals(Addressee.Target.ASSISTANT,Addressee.infer("换我来听","","",true));
    }

    @Test void retireTheOriginalVoiceOnlyForAnExplicitTelephoneHandoff() {
        for (String phrase : List.of("换我来说，下雨能去哪儿？","现在换我来接电话。我们不开车。",
                "换他来接听","麻烦换个人来接一下电话","换成她来讲","把电话给我妈妈","我让我爸接电话")) {
            assertTrue(Addressee.handoff(phrase),phrase);
            assertEquals(Addressee.Target.ASSISTANT,Addressee.infer(phrase,"","",true),phrase);
        }
        for (String phrase : List.of("别换人接听","暂时不需要换人来接电话","不要把电话给别人",
                "先不用换我来说","我来接孩子","换我来接孩子","换我来接你","我想换个电话号码")) {
            assertFalse(Addressee.handoff(phrase),phrase);
        }
        assertTrue(Addressee.handoff("不用换她来听，现在换我来接电话"));
    }

    @Test void aNameFollowedByAnIncompleteVerbCannotTakeTheFloorOrVetoAnActualRequest() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,920);
        f.observe("taken",900,920,"");
        assertEquals(Addressee.Target.UNKNOWN,f.recipient("小账帮。",850));
        assertFalse(f.shouldTake(true,"小账帮。",960,964));
        voice(f,940,1200);
        f.recipient("小郑帮我把。",1200);
        assertFalse(f.shouldTake(true,"小郑帮我把。",1280,1280));
        assertEquals(Addressee.Target.BYSTANDER,f.recipient("小郑帮我把纸箱放到",1750));
        f.hint(f.resolve("unknown","小郑帮我把纸箱放到",1750,1750),1750);
        assertTrue(f.protectedSpeech());
        f.recipient("改成明天",1800);
        f.hint("request",1800);
        assertTrue(f.shouldTake(true,"改成明天",1800,1800));
    }

    @Test void keepPlaybackWhileTheNamedPersonsInstructionIsStillGrowing() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,1200);
        f.observe("taken",1160,1200,"");
        f.recipient("小陈，你爸做。",1180);
        assertFalse(f.shouldTake(true,"小陈，你爸做。",1200,1200));
        voice(f,1220,2360);
        f.recipient("小陈，你把桌上的水杯。",2160);
        assertFalse(f.shouldTake(true,"小陈，你把桌上的水杯。",2300,2360));
        assertEquals(Addressee.Target.BYSTANDER,f.recipient("小陈，你把桌上的水杯拿给我",2520));
        f.hint(f.resolve("unknown","小陈，你把桌上的水杯拿给我",2520,2540),2520);
        assertTrue(f.protectedSpeech());
        assertFalse(f.shouldTake(true,"小陈，你把桌上的水杯拿给我",2540,2540));
    }

    @Test void incompleteNamedInstructionCannotPermanentlyBlockARealQuestion() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,2300);
        f.observe("taken",2160,2300,"");
        f.recipient("老李，您把架子上的东西",2240);
        assertFalse(f.shouldTake(true,"老李，您把架子上的东西",2300,2320));
        assertEquals(Addressee.Target.ASSISTANT,f.recipient("老李，你把刚才的方法再解释一下，怎么做？",2400));
        f.hint("request",2400);
        assertTrue(f.shouldTake(true,"老李，你把刚才的方法再解释一下，怎么做？",2430,2440));
    }

    @Test void addressGuardExpiresAndDoesNotChangeDefaultOrExplicitCommands() {
        var object="小周，你把椅子上的东西";
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("小周你把时间改成明天"));
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("小周你有吗"));
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,2940);
        f.observe("taken",2600,2660,"");
        f.recipient(object,2700);
        assertTrue(f.shouldTake(true,object,2940,2940));
        var plain=new OverlapFloor(this,true,true,false,true,false);
        plain.begin(true);
        // 既有称呼检查本来就覆盖前 2.2 秒。在它到期后核对关闭保护不会获得新增的两拍。
        voice(plain,60,2300);
        plain.observe("taken",2160,2300,"");
        plain.recipient(object,2240);
        assertTrue(plain.shouldTake(true,object,2300,2320));
    }

    private OverlapFloor addressPair(String first,String second,long firstAt,long secondAt) {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,1840);
        f.observe("taken",1740,1840,"");
        voice(f,1860,(int)firstAt+60);
        f.recipient(first,firstAt);
        f.transcript("unknown",firstAt,false,first,firstAt+60);
        voice(f,(int)firstAt+80,2960);
        f.recipient(second,secondAt);
        f.transcript("unknown",secondAt,false,second,2960);
        return f;
    }

    @Test void aPoliteAddressNeedsAnObjectAndCannotOverrideAPlaybackRequest() {
        assertEquals(Addressee.Fragment.OBJECT,Addressee.fragment("老孙，麻烦您先把窗边的行李"));
        assertEquals(Addressee.Fragment.OBJECT,Addressee.fragment("小张，请你把两把椅子"));
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("麻烦您先把窗边的行李"));
        assertEquals(Addressee.Target.BYSTANDER,target("小张，请你把两把椅子搬走"));
        assertEquals(Addressee.Target.ASSISTANT,target("小张，请你把播放速度放慢一点"));
        assertEquals(Addressee.Target.ASSISTANT,target("老孙，您先帮我把语速放"));
    }

    @Test void politeOpeningProtectsOnlyAnUnfinishedAddress() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,900);
        f.observe("taken",860,900,"");
        voice(f,920,1300);
        for(String phrase:List.of("老林，麻烦。","小徐，麻烦您","小徐，请你先把")) {
            f.recipient(phrase,1280);
            assertFalse(f.shouldTake(true,phrase,1280,1300),phrase);
        }
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("老林"));
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("老林，麻烦您讲一遍"));
        assertEquals(Addressee.Fragment.NONE,Addressee.fragment("麻烦您"));
        f.recipient("老林，麻烦您解释一下",1360);
        assertTrue(f.shouldTake(true,"老林，麻烦您解释一下",1360,1420));
    }

    @Test void onlyTheFirstSyllableOfTheObjectMayBeCorrectedDuringExpansion() {
        String first="小冯，麻烦你把花",more="小冯，麻烦你把画框旁的";
        var f=addressPair(first,more,2120,2480);
        assertFalse(f.shouldTake(true,more,3020,3100));
        assertTrue(addressPair(first,"小冯，麻烦你把画",2120,2480)
                .shouldTake(true,"小冯，麻烦你把画",3020,3100));
        assertTrue(addressPair(first+"盆",more,2120,2480).shouldTake(true,more,3020,3100));
        assertTrue(addressPair("老冯，麻烦你把花",more,2120,2480).shouldTake(true,more,3020,3100));
        String change="小冯，麻烦你帮我把画框旁的";
        assertTrue(addressPair(first,change,2120,2480).shouldTake(true,change,3020,3100));
        String ask="小冯，麻烦你把画框怎么摆讲一遍";
        assertTrue(addressPair(first,ask,2120,2480).shouldTake(true,ask,3020,3100));
    }

    @Test void extendingARequestForAnObjectCanWaitForTheFinalVerb() {
        String incomplete="小周，您先帮我把柜子上的东西";
        var f=addressPair("小周，您先帮我把柜子",incomplete,2380,2740);
        assertFalse(f.shouldTake(true,incomplete,2740,3080));
        // 末声后仍在等待已经送出的最后一窗，不能提前淘汰原回答。
        assertFalse(f.shouldTake(true,incomplete,3100,3200));
        String command=incomplete+"递给我";
        assertEquals(Addressee.Target.BYSTANDER,f.recipient(command,3160));
        f.hint(f.resolve("unknown",command,3160,3220),3160);
        assertTrue(f.protectedSpeech());
        assertFalse(f.shouldTake(true,command,3160,3220));
    }

    @Test void staleRepeatedOrReplacedWordsCannotRenewAnAddress() {
        String a="小赵，你先帮我把房间里",b=a+"的袋子";
        assertTrue(addressPair(b,b,2380,2740).shouldTake(true,b,2740,3040));
        assertTrue(addressPair(a,b,2740,2740).shouldTake(true,b,2740,3040));
        assertTrue(addressPair(a,b,1980,2740).shouldTake(true,b,2740,3040));
        assertTrue(addressPair("小赵你把窗外",b,2380,2740).shouldTake(true,b,2740,3040));
        var shortOnly=addressPair(a,b,2380,2740);
        shortOnly.recipient(b+"和",2860);
        assertTrue(shortOnly.shouldTake(true,b,2860,3040));
        var stale=addressPair(a,b,2120,2460);
        assertTrue(stale.shouldTake(true,b,2960,3120));
    }

    @Test void extendedObjectReviewExpiresEvenWithMoreSpeechAndYieldsToCommands() {
        String a="小陈，你先帮我把外面",b=a+"的东西";
        var f=addressPair(a,b,2380,2740);
        assertFalse(f.shouldTake(true,b,2740,3000));
        assertTrue(f.shouldTake(true,b,3320,3320));
        f=addressPair(a,b,2380,2860);
        voice(f,2980,3460);
        f.recipient(b+"和包",3380);
        f.transcript("unknown",3380,false,b+"和包",3460);
        assertFalse(f.shouldTake(true,b+"和包",3380,3460));
        voice(f,3480,3480);
        assertTrue(f.shouldTake(true,b+"和包",3380,3480));
        for (String ask : List.of("等一下","改成明天","小陈，刚才你说的要怎么选？","小陈你把语速放慢一点")) {
            f=addressPair(a,b,2380,2740);
            assertEquals(Addressee.Target.ASSISTANT,f.recipient(ask,2960),ask);
            assertTrue(f.shouldTake(true,ask,2960,3020),ask);
        }
    }

    @Test void lateAtdCanConfirmTheShortHintOnceButNotAfterARevision() {
        for(boolean revised:List.of(false,true)) {
            events.clear();
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,200);
            assertTrue(f.shortAsr("不对改成明天",200,200));
            f.resolveShort("request","不对改成明天",200,200);
            assertFalse(events.contains("playback_paused"));
            voice(f,220,320);
            if (revised) {
                assertTrue(f.shortAsr("小张把包拿来",300,320));
                f.hint(f.resolveShort("unknown","小张把包拿来",300,320),300);
            }
            f.observe("speak",320,320,"");
            f.observe("speak",320,320,"");
            assertEquals(revised ? 0 : 1,events.stream().filter("playback_paused"::equals).count());
            assertFalse(f.requested());
        }
    }

    @Test void startupErrorDegradesAndRepeatedCloseIsSafe() {
        String property="mjsip.atd.vadLibrary";
        var before=System.getProperty(property);
        try {
            System.setProperty(property,"nonabsolute");
            var evidence=new CallerEvidence(true,(k,p,n,t)->fail(k),Runnable::run,this::trace);
            evidence.frame(new byte[320],new byte[640],20,20,false,false);
            evidence.frame(new byte[320],new byte[640],40,40,false,false);
            assertEquals(List.of("vad_unavailable"),events);
            assertFalse(evidence.speaking());
            evidence.close();
            evidence.close();
        } finally {
            if (before==null) System.clearProperty(property);
            else System.setProperty(property,before);
        }
    }

    @Test void urgentRevisionPausesReversiblyOnlyWithCurrentEvidence() {
        for(boolean supported:List.of(false,true)) {
            vad=supported;
            events.clear();
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,200);
            f.observe("speak",180,200,"");
            assertTrue(f.shortAsr("不对改成明天",200,200));
            assertEquals("unknown",f.resolveShort("request","不对改成明天",200,200));
            assertEquals(supported,events.contains("early_command"));
            assertEquals(supported,events.contains("playback_paused"));
            assertFalse(f.requested());
            assertFalse(events.contains("floor_taken"));
            f.hint("aside",220);
            assertEquals(supported,events.contains("playback_resumed"));
        }
    }
}
