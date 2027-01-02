package com.remond.speechgateway.playbook;

import com.remond.speechgateway.provider.atd.PlaybookBooking;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DigitMenuTest {
    private static final String BOOK="""
            id: directory
            initial: select
            scenes:
              select:
                field: extension
                say: 请输入四位分机。
                accept: [keypad]
                pattern: ^[0-9]{4}$
                keypad_finish: full
                total_timeout_ms: 3000
                inter_digit_timeout_ms: 500
                retries: 1
                on:
                  match_0066: known
                  exhausted: front
                  cancelled: front
              known:
                say: 服务菜单
                on:
                  key_0: select
              front:
                action: end_call
            """;
    private final Rehearsal sim=new Rehearsal(Playbook.compile(BOOK),new PlaybookBooking());
    private void step(String type,String value) { sim.apply(new Rehearsal.Step(type,value,sim.view().prompt())); }

    @Test void directoryHasNoImplicitDialOrDigitLog() {
        step("key","0066");
        assertEquals("known",sim.view().scene());
        assertTrue(sim.view().waiting().isEmpty());
        assertFalse(sim.view().events().toString().contains("0066"));
        step("key","0");
        step("key","0123");
        assertEquals("select",sim.view().scene());
        step("key","0000");
        assertEquals("front",sim.view().scene());
    }
    @Test void interDigitAndTotalDeadlineAreIndependent() {
        step("key","00");
        step("elapse","500");
        assertEquals("select",sim.view().scene());
        step("sent","");
        step("elapse","3000");
        assertTrue(sim.view().ended());
    }
    @Test void allowOnlyDiscreteSizesAndNoUncontrolledQuery() {
        assertThrows(IllegalArgumentException.class,()->Playbook.compile(BOOK.replace("0066","006")));
        assertThrows(IllegalArgumentException.class,()->Playbook.compile(BOOK.replace("field: extension","field: extension\n    also_digits: 5")));
        assertThrows(IllegalArgumentException.class,()->Playbook.compile(PlaybookSamples.sources().getFirst()
                .replace("field: order_suffix","field: account")));
        var hash=new Rehearsal(Playbook.compile(BOOK.replace("keypad_finish: full","keypad_finish: \"#\"\n    star: clear\n    also_digits: 6")
                .replace("match_0066: known","match_0066: known\n      match_001166: known")),new PlaybookBooking());
        hash.apply(new Rehearsal.Step("key","00116#",0));
        assertEquals("select",hash.view().scene());
        hash.apply(new Rehearsal.Step("key","8*001166#",0));
        assertEquals("known",hash.view().scene());
    }
}
