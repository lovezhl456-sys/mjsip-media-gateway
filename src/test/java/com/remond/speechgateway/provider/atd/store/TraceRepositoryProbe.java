package com.remond.speechgateway.provider.atd.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 只显式指定 -Dtest=TraceRepositoryProbe 运行。隔离实例须预置停用的两种合成配置。 */
class TraceRepositoryProbe {
    private static String id() { return UUID.randomUUID().toString(); }

    @Test void syntheticDailyAndEvaluationLedgers() throws Exception {
        var url=System.getenv("MJSIP_ATD_DB_URL");
        if (!"true".equals(System.getenv("MJSIP_TRACE_SYNTHETIC")) || url==null
                || !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/voice_gateway"))
            fail("Requires an isolated synthetic loopback database");
        var connections=MysqlConnections.fromEnvironment();
        try (var c=connections.open();var p=c.prepareStatement("""
                SELECT COUNT(*) FROM atd_model_profile WHERE profile_name IN (?,?)
                 AND enabled=FALSE AND model='mock' AND key_env=''
                """)) {
            p.setString(1,GptTariff.DAILY);
            p.setString(2,GptTariff.EVALUATION);
            try (var r=p.executeQuery()) { assertTrue(r.next()); assertEquals(2,r.getInt(1)); }
        }

        var repo=new TraceRepository(new ObjectMapper());
        long total=repo.count();
        String ledger=id(), other=id(), eval=id(), unsent=id(), call=id(), local=id();
        charge(connections,GptTariff.DAILY,ledger,"ACTUAL","0.05",13,9);
        charge(connections,GptTariff.DAILY,ledger,"UNKNOWN","0.11",null,null);
        charge(connections,GptTariff.DAILY,ledger,"RESERVED","0.17",null,null);
        charge(connections,GptTariff.DAILY,ledger,"UNSENT","0",null,null);
        charge(connections,GptTariff.DAILY,other,"ACTUAL","0.000000000001",1,1);
        charge(connections,GptTariff.DAILY,unsent,"UNSENT","0",null,null);
        charge(connections,GptTariff.EVALUATION,eval,"ACTUAL","0.99",77,12);
        charge(connections,GptTariff.EVALUATION,ledger,"ACTUAL","0.99",77,12);
        assertEquals(total+2,repo.count());
        assertTrue(repo.find("ledger-"+eval).isEmpty());
        assertTrue(repo.find("ledger-"+unsent).isEmpty());
        var old=repo.find("ledger-"+ledger).orElseThrow();
        assertEquals("ledger",old.get("source"));
        assertEquals("unknown",old.get("status"));
        assertNull(old.get("durationMs"));
        assertEquals("",old.get("model"));
        assertEquals(List.of(),old.get("events"));
        var bill=(Map<?,?>)old.get("billing");
        assertEquals(3L,bill.get("requests"));
        assertEquals(13L,bill.get("inputTokens"));
        assertEquals(9L,bill.get("outputTokens"));
        assertEquals(1L,bill.get("unknown"));
        assertEquals(0,new BigDecimal("0.05").compareTo((BigDecimal)bill.get("actualUsd")));
        assertEquals(0,new BigDecimal("0.28").compareTo((BigDecimal)bill.get("heldUsd")));

        long started=System.currentTimeMillis()+1000;
        var events=List.of(Map.of("at",80,"kind","commit","turn",1,"text","合成语句 📞"));
        var live=Map.<String,Object>of("id",call,"ledgerId",ledger,"startedAt",started,"source","daily",
                "status","live","events",List.of());
        repo.save(live);
        var closed=Map.<String,Object>of("id",call,"ledgerId",ledger,"startedAt",started,"source","daily",
                "status","closed","events",events);
        repo.save(closed);
        repo.save(live);
        assertEquals(total+2,repo.count());
        var linked=repo.find("ledger-"+ledger).orElseThrow();
        assertEquals(call,linked.get("id"));
        assertEquals("closed",linked.get("status"));
        assertEquals(events,linked.get("events"));
        assertEquals(bill,linked.get("billing"));
        assertEquals(linked,repo.find(call).orElseThrow());
        repo.save(Map.of("id",local,"source","check","startedAt",started+1,"status","closed","events",events));
        assertEquals(total+3,repo.count());
        var page=repo.recent(2,0);
        assertEquals(local,page.get(0).get("id"));
        assertFalse(page.get(0).containsKey("billing"));
        assertEquals(linked,page.get(1));
        assertEquals(List.of(linked),repo.recent(1,1));
        assertTrue(repo.recent(50,(int)total+3).isEmpty());

        assertThrows(StoreException.class,()->repo.save(Map.of("id",id(),"ledgerId",ledger,
                "source","daily","startedAt",started,"status","closed","events",List.of())));
        assertEquals(linked,repo.find(call).orElseThrow());
        checkBurst(repo,started+2);
    }

    private static void checkBurst(TraceRepository repo,long time) throws Exception {
        long before=repo.count();
        String text="合成".repeat(140_000);
        var packet=Map.<String,Object>of("id",id(),"source","check","startedAt",time,"status","live","events",
                List.of(Map.of("kind","commit","at",1,"turn",1,"text",text)));
        var pool=Executors.newFixedThreadPool(4);
        try {
            var jobs=new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i=0;i<4;i++) jobs.add(pool.submit(()->repo.save(packet)));
            for (var job:jobs) job.get(15,TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(before+1,repo.count());
        assertEquals(packet.get("events"),repo.recent(50,0).get(0).get("events"));
    }

    private static void charge(MysqlVoiceStore.Connections db,String profile,String call,String state,
                               String cost,Integer input,Integer output) throws Exception {
        try (var c=db.open();var p=c.prepareStatement("""
                INSERT INTO atd_model_request
                  (profile_name,request_id,call_id,profile_version,input_token_limit,output_token_limit,
                   input_usd_per_million,output_usd_per_million,reserved_usd,charged_usd,state,
                   input_tokens,output_tokens,settled_at)
                VALUES (?,?,?,1,100,100,1,1,?,?,?,?,?,IF(?='RESERVED',NULL,CURRENT_TIMESTAMP(6)))
                """)) {
            p.setString(1,profile);
            p.setString(2,id());
            p.setString(3,call);
            p.setBigDecimal(4,new BigDecimal(cost));
            p.setBigDecimal(5,new BigDecimal(cost));
            p.setString(6,state);
            p.setObject(7,input);
            p.setObject(8,output);
            p.setString(9,state);
            assertEquals(1,p.executeUpdate());
        }
    }
}
