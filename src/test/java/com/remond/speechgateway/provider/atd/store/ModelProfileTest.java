package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ModelProfileTest {
    private static final String REMOTE = "https://speech.example/v1/chat/completions";
    private static final String LOCAL = "http://127.0.0.1:19400/v1/chat/completions";
    private static final Map<String, String> DEPLOYMENT = Map.of(
            "MJSIP_ATD_LLM_HOST", "speech.example",
            "MJSIP_ATD_LLM_KEY_ENV", "VOICE_MODEL_TOKEN",
            "VOICE_MODEL_TOKEN", "synthetic",
            "PRIVATE_VALUE", "not-a-credential-for-this-service");

    private ModelProfile profile(String url, String variable) {
        return new ModelProfile("support", 1, URI.create(url), "speech-model", variable, 15000, 1024,
                new BigDecimal("0.000001"), new BigDecimal("2.25"), new BigDecimal("30"), BigDecimal.ZERO, false);
    }

    @Test void remoteCredentialsRequireHostAndVariablePinnedOutsideTheDatabase() {
        var valid = profile(REMOTE, "VOICE_MODEL_TOKEN");
        assertEquals("synthetic", valid.credential(DEPLOYMENT));
        assertThrows(StoreException.class, () -> valid.credential(Map.of()));
        var wrongHost = profile("https://speech.example.invalid/v1/chat/completions", "VOICE_MODEL_TOKEN");
        assertThrows(StoreException.class, () -> wrongHost.credential(DEPLOYMENT));
        var wrongVariable = profile(REMOTE, "PRIVATE_VALUE");
        assertThrows(StoreException.class, () -> wrongVariable.credential(DEPLOYMENT));
        assertFalse(valid.toString().contains("speech.example"));
        assertFalse(valid.toString().contains("VOICE_MODEL_TOKEN"));
        assertFalse(valid.toString().contains("synthetic"));
    }

    @Test void loopbackMustBeExplicitAndCannotReceiveAnApiKey() {
        var mock = profile(LOCAL, "");
        assertThrows(StoreException.class, () -> mock.credential(DEPLOYMENT));
        assertEquals("", mock.credential(Map.of("MJSIP_ATD_ALLOW_LOCAL_LLM", "true")));
        assertThrows(StoreException.class, () -> profile(LOCAL, "VOICE_MODEL_TOKEN"));
    }

    @Test void dailyGptRequiresExplicitSwitchAndFixedBillingAndNoTestPermission() {
        var env=new java.util.HashMap<>(Map.of("MJSIP_ATD_GATEWAY_PORT","8790",
                "MJSIP_ATD_GATEWAY_PROVIDER","openai","MJSIP_ATD_GATEWAY_MODE","daily-gpt"));
        var profile=new ModelProfile("mjsip_daily_gpt",1,java.net.URI.create("http://127.0.0.1:8790/v1/chat/completions"),
                "gpt-5.4-mini-2026-03-17","",18000,192,new java.math.BigDecimal("0.75"),
                new java.math.BigDecimal("4.50"),new java.math.BigDecimal("50"),java.math.BigDecimal.ZERO,true);
        assertEquals("",profile.credential(env));
        for(var flag:java.util.List.of("MJSIP_ATD_GATEWAY_PORT","MJSIP_ATD_GATEWAY_PROVIDER","MJSIP_ATD_GATEWAY_MODE")) {
            var changed=new java.util.HashMap<>(env);
            changed.remove(flag);
            assertThrows(StoreException.class,()->profile.credential(changed));
        }
        assertThrows(StoreException.class,()->profile(LOCAL,"").credential(env));
        env.put("MJSIP_ATD_TEST_PIN","a".repeat(64));
        assertThrows(StoreException.class,()->profile.credential(env));
    }

    @Test void phoneSupportsLunaWithoutChangingTheEvaluationSnapshot() {
        var endpoint=URI.create("http://127.0.0.1:8790/v1/chat/completions");
        var input=new BigDecimal("0.1");
        var output=new BigDecimal("0.5");
        var budget=new BigDecimal("50");
        var p=new ModelProfile("mjsip_daily_gpt",2,endpoint,"gpt-6-luna","",18000,192,
                input,output,budget,BigDecimal.ZERO,true);
        assertEquals("",p.credential(Map.of("MJSIP_ATD_GATEWAY_PORT","8790","MJSIP_ATD_GATEWAY_PROVIDER","openai",
                "MJSIP_ATD_GATEWAY_MODE","daily-gpt")));
        assertEquals(0,p.reserveCost(1000,192).compareTo(new BigDecimal("0.000221")));
        assertEquals(0,p.settledCost(new Usage(Usage.State.ACTUAL,1000,20,400,200))
                .compareTo(new BigDecimal("0.000079")));
        assertFalse(new ModelProfile("mjsip_eval_gpt",1,endpoint,"gpt-6-luna","",18000,192,
                input,output,budget,new BigDecimal("0.05"),true).dailyGpt());
        assertFalse(new ModelProfile("mjsip_daily_gpt",2,endpoint,"gpt-6-luna","",18000,192,
                new BigDecimal("0.75"),new BigDecimal("4.50"),budget,BigDecimal.ZERO,true).dailyGpt());
        assertTrue(new ModelProfile("mjsip_daily_gpt",3,endpoint,"gpt-5.4-mini-2026-03-17","",18000,192,
                new BigDecimal("0.75"),new BigDecimal("4.50"),budget,BigDecimal.ZERO,true).dailyGpt());
    }

    @Test void gatewayCannotBeRepointedByDatabaseOrLocalTestFlag() {
        String url="http://127.0.0.1:8790/v1/chat/completions";
        var env=Map.of("MJSIP_ATD_GATEWAY_PORT","8790","MJSIP_ATD_ALLOW_LOCAL_LLM","true",
                "MJSIP_ATD_GATEWAY_PROVIDER","openai","MJSIP_ATD_TEST_PIN","a".repeat(64));
        var local=new ModelProfile("phone",1,URI.create(url),"qwen","",12000,128,
                BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,false);
        assertEquals("",local.credential(Map.of("MJSIP_ATD_GATEWAY_PORT","8790")));
        assertThrows(StoreException.class,()->local.credential(env));
        var valid=new ModelProfile("phone",1,URI.create(url),"snapshot","",12000,192,
                BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ZERO,true);
        assertEquals("",valid.credential(env));
        assertThrows(StoreException.class,()->valid.credential(Map.of("MJSIP_ATD_GATEWAY_PORT","9999")));
        assertThrows(StoreException.class,()->profile(url,"").credential(env));
        assertThrows(StoreException.class,()->profile(LOCAL,"").credential(env));
        assertThrows(StoreException.class,()->profile(REMOTE,"VOICE_MODEL_TOKEN").credential(env));
    }

    @Test void invalidEndpointsAreRejectedWithoutDisclosingTheirValues() {
        for (String url : new String[]{
                "http://speech.example/v1/chat/completions", "https://speech.example:9443/v1/chat/completions",
                "https://person@speech.example/v1/chat/completions", REMOTE + "?value=private", REMOTE + "#private",
                "https://speech.example/../chat/completions", "https://speech.example/v1/other",
                "https://speech.example/%2e%2e/chat/completions"}) {
            var error = assertThrows(StoreException.class, () -> profile(url, "VOICE_MODEL_TOKEN"));
            assertEquals(StoreException.Reason.CONFIGURATION, error.reason());
            assertFalse(error.toString().contains(url));
        }
    }

    @Test void pricesPreserveSingleTokenPrecisionWithoutBinaryRounding() {
        var profile = profile(REMOTE, "VOICE_MODEL_TOKEN");
        assertEquals(0, profile.charge(1, 0).compareTo(new BigDecimal("0.000000000001")));
        assertEquals(0, profile.charge(1, 1).compareTo(new BigDecimal("0.000002250001")));
        assertEquals(0, profile.charge(1000000, 1000000).compareTo(new BigDecimal("2.250001")));
        assertThrows(IllegalArgumentException.class, () -> profile.charge(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> Usage.actual(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new Usage(Usage.State.UNKNOWN, 5, 0));
        assertThrows(IllegalArgumentException.class, () -> new Reservation("support", "", "id", BigDecimal.ONE));
    }

    @Test void credentialsAndDriverFlagsCannotBeEmbeddedInTheJdbcUrl() {
        assertTrue(MysqlConnections.connectionUrl("jdbc:mysql://db.example:3306/voice")
                .contains("sslMode=VERIFY_IDENTITY"));
        assertTrue(MysqlConnections.connectionUrl("jdbc:mysql://127.0.0.1:3307/voice")
                .contains("allowLoadLocalInfile=false"));
        for (var url : new String[]{"jdbc:mysql://db.example/voice?password=private",
                "jdbc:mysql://user:private@db.example/voice", "jdbc:mysql://db.example/voice#private",
                "jdbc:mysql://one,two/voice", "jdbc:mysql://db.example:65536/voice", "jdbc:mysql://db.example/",
                "jdbc:mysql://db.example/%3F", "jdbc:mysql:loadbalance://a,b/voice", "jdbc:sqlite:voice.db"}) {
            var error = assertThrows(StoreException.class, () -> MysqlConnections.connectionUrl(url));
            assertFalse(error.toString().contains("private"));
        }
    }
}
