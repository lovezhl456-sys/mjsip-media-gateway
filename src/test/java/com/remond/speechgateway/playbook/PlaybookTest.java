package com.remond.speechgateway.playbook;

import com.remond.speechgateway.provider.atd.PlaybookBooking;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlaybookTest {
    private final String source = PlaybookSamples.sources().getFirst();
    private final Rehearsal sim = new Rehearsal(Playbook.compile(source), new PlaybookBooking());

    private void step(String type, String value) { sim.apply(new Rehearsal.Step(type, value, 0)); }
    private void say(String value) { step("speech", value); }
    private void key(String value) { step("key", value); }
    private void sent() { sim.apply(new Rehearsal.Step("sent", "", sim.view().prompt())); }
    private long ticket() { return sim.view().waiting().getLast().token(); }
    private void result(long ref, String value) { sim.apply(new Rehearsal.Step("result", value, ref)); }
    private void at(String name) { assertEquals(name, sim.view().scene()); }
    private void bad(String from, String to) {
        String invalid = source.replace(from, to);
        assertNotEquals(source, invalid);
        assertThrows(IllegalArgumentException.class, () -> Playbook.compile(invalid), from);
    }

    @Test void safeYamlAndEditorRoundTrip() {
        for (String yaml : PlaybookSamples.sources()) {
            var data = PlaybookYaml.read(yaml);
            var output = PlaybookYaml.write(data);
            assertEquals(data, PlaybookYaml.read(output));
            assertEquals(Playbook.compile(yaml).size(), Playbook.compile(output).size());
            Playbook.compile(yaml.replace("\"on\":", "on:"));
        }
        bad("initial: menu", "initial: menu\ninitial: booking");
        bad("  collect:", "  menu:");
        bad("  collect:", "  collect: &loop");
        bad("  collect:", "  collect: !!java.util.Date");
        bad("name: 售后与预约演练", "url: http://invalid");
        bad("initial: menu", "initial: lookup");
        bad("key_1: collect", "key_1: elsewhere");
        bad("key_1: collect", "key_1: submit");
        bad("key_1: collect", "key_1: in_service");
        bad("key_1: collect", "key_1: lookup");
        bad("intent_booking: booking", "intent_open_url: booking");
        bad("action: submit_booking", "action: execute");
        bad("after_sent: collect", "after_sent: missing");
        bad("15000", "1200");
        bad("retries: 1", "retries: 5");
        bad("[0-9]{6}", ".*");
        bad("      missing: missing", "      missing: menu");
        bad("      missing: missing", "");
        bad("keypad_finish: \"#\"", "keypad_finish: \"0\"");
        assertThrows(IllegalArgumentException.class, () -> Playbook.compile(source + "\n---\nx: y\n"));
    }

    @Test void officialSpeechAndKeypadConvergeAndOnlyCompleteReceiptsAdvance() {
        sent();
        say("我想查订单"); at("collect");
        assertEquals(2, sim.view().lines().size());
        sent(); say("订单号是九零七零四二");
        at("lookup");
        assertEquals("shipped", sim.view().waiting().getFirst().suggested());
        result(ticket(), "shipped"); at("shipped");
        step("elapse", "30000"); at("shipped");
        sent(); at("menu");
        key("1"); at("collect");
        key("12#"); at("collect");
        assertEquals(1, sim.view().events().stream().filter(e -> e.event().equals("retry")).count());
        key("00"); say("九零七零四二"); at("collect");
        key("1020##"); at("lookup");
        assertEquals(1, sim.view().waiting().size());
        assertEquals("shipped", sim.view().waiting().getFirst().suggested());
        assertFalse(sim.view().events().toString().contains("001020"));
    }

    @Test void correctionRevokesTheOldReplyWithoutBlockingOrChangingTheNewQuery() {
        key("1907042#");
        long old = ticket();
        say("不对，查另一个"); at("collect");
        key("000011#");
        long fresh = ticket();
        assertNotEquals(fresh, old);
        result(old, "shipped"); at("lookup");
        assertEquals("late_result", sim.view().events().getLast().event());
        result(fresh, "missing"); at("missing");
        sent(); at("collect");
        key("907042#"); result(ticket(), "503"); at("unavailable");
        sent(); key("1907042#"); result(ticket(), "timeout"); at("unavailable");
        assertTrue(sim.view().events().stream().anyMatch(e -> e.detail().equals("timeout")));
    }

    @Test void totalAndDigitTimeoutRunWithoutDetectorEventsAndRetireOnExit() {
        key("1"); sent(); step("elapse", "14000"); key("9");
        assertEquals(1000, sim.view().remaining());
        step("elapse", "1000"); at("collect"); sent();
        key("0"); step("elapse", "5000"); at("assistance");
        result(ticket(), "unavailable"); at("no_seat"); sent(); at("menu"); sent();
        step("elapse", "6000"); assertEquals(9000, sim.view().remaining());
        step("elapse", "9000"); sent(); step("elapse", "15000"); at("goodbye");
        sent(); assertTrue(sim.view().ended());
    }

    @Test void seatIsNotBridgedUntilActualConnectionAndReturnsToCollection() {
        key("1"); say("转人工"); long seat = ticket();
        result(seat, "queued"); at("assistance");
        result(seat, "answering"); at("assistance");
        result(seat, "bridged"); at("in_service");
        key("10#"); say("查订单"); at("in_service");
        result(seat, "returned_to_ai"); at("collect");
        key("*0"); result(ticket(), "rejected"); at("rejected_seat"); sent(); at("menu");
        key("0"); result(ticket(), "busy"); at("busy"); sent();
        key("0*"); at("menu"); assertTrue(sim.view().waiting().isEmpty());
    }

    @Test void changedConditionsUndoAndExplicitConfirmationUseLatestDeliveredVersion() {
        key("2"); sent();
        say("周三下午三点，两个人"); at("booking");
        assertEquals("周三", sim.view().fields().get("day"));
        assertEquals("下午三点", sim.view().fields().get("time"));
        assertEquals("两个人", sim.view().fields().get("party"));
        say("确认提交"); at("booking"); assertTrue(sim.view().waiting().isEmpty());
        sent(); say("改到周五"); assertEquals("周五", sim.view().fields().get("day"));
        sent(); say("改成四个人"); sent(); say("撤回刚才的人数修改");
        assertEquals("两个人", sim.view().fields().get("party"));
        sent(); assertTrue(sim.view().readyToConfirm());
        say("嗯"); at("booking"); sent();
        say("确认提交"); at("submit"); long ref = ticket();
        say("取消预约"); at("menu");
        assertEquals("submitted", sim.view().transaction());
        result(ref, "accepted"); at("menu");
        assertEquals("accepted", sim.view().transaction());
        key("2"); assertTrue(sim.view().waiting().isEmpty());
        assertEquals(1, sim.view().events().stream().filter(e -> e.detail().equals("SUBMIT")).count());
    }

    @Test void pauseIsSilentAndKeepsConditionsButCannotReuseTheOldConfirmation() {
        say("我要预约周三下午三点两个人");
        assertEquals(2, sim.view().lines().size(), "完整条件无需先发收集提示");
        sent();
        say("停一下");
        at("booking");
        assertEquals(0, sim.view().prompt());
        assertFalse(sim.view().readyToConfirm());
        assertEquals("周三", sim.view().fields().get("day"));
        say("继续"); at("booking");
        assertTrue(sim.view().lines().getLast().text().contains("周三下午三点"));
        say("确认提交"); at("booking");
        sent(); say("确认提交？"); at("booking");
        sent(); say("确认提交"); at("submit");
        say("确认提交"); at("submit");
        assertEquals(1, sim.view().waiting().size());
        result(ticket(), "accepted"); at("booked");
    }

    @Test void spokenStopWithdrawsAQueryAndDoesNotPlayItsLateAnswer() {
        key("1907042#");
        long old = ticket();
        say("停"); at("collect"); assertEquals(0, sim.view().prompt());
        result(old, "shipped"); at("collect");
        assertTrue(sim.view().events().getLast().event().equals("late_result"));
        say("九零七零四二"); at("lookup");
        assertNotEquals(old, ticket());
    }

    @Test void templatesUseBoundedNumbersAndNoGeneralExpressions() {
        String template = source.replace("后六位", "后{{digits}}位")
                .replace("还没收到完整的六位号码", "还可输入{{remaining}}次");
        var demo = new Rehearsal(Playbook.compile(template), new PlaybookBooking());
        demo.apply(new Rehearsal.Step("key", "1", 0));
        assertTrue(demo.view().lines().getLast().text().contains("后6位"));
        demo.apply(new Rehearsal.Step("key", "01#", 0));
        assertTrue(demo.view().lines().getLast().text().contains("还可输入1次"));
        bad("后六位", "后{{order_suffix}}位");
        bad("售后与预约演练", "http://invalid");
    }

    @Test void spokenFullWidthNumeralsPassThroughNormalizationBeforeCollection() {
        key("1"); say("００幺０两零"); at("lookup");
        assertEquals("shipped", sim.view().waiting().getFirst().suggested());
    }

    @Test void malformedInputCannotAuthorizeAnActionOrTriggerTransfer() {
        say("不想预约任何东西"); at("menu");
        say("我不需要人工"); assertTrue(sim.view().waiting().isEmpty());
        assertEquals("", FlowInput.intent("我要".repeat(125) + "。"));
        assertEquals("", FlowInput.digits("不是九零七零四二"));
        assertEquals("001020", FlowInput.digits(FlowInput.compact("００幺０两零")));
        assertTrue(FlowInput.confirm("确认提交"));
        assertFalse(FlowInput.confirm("不要确认提交"));
    }

    @Test void withdrawalClearsAllFieldsBeforeConfirmationAndTimeoutRetainsARealReceipt() {
        say("预约"); say("明天上午十点三位"); sent();
        say("取消预约"); at("cancelled");
        assertTrue(sim.view().fields().isEmpty());
        sent(); key("2"); say("后天下午四点三位"); sent(); say("确认提交"); at("submit");
        long ref = ticket();
        result(ref, "timeout"); at("pending");
        assertEquals("unknown", sim.view().transaction());
        result(ref, "accepted"); at("pending"); assertEquals("accepted", sim.view().transaction());
    }
}
