package com.remond.speechgateway.media.webrtc;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;

/** 服务端登记候选和 ICE 服务。浏览器只拿短期 TURN 凭据，SDP 和网页请求不能设置服务器地址。 */
public final class IcePolicy {
    private static final Pattern URL=Pattern.compile(
            "(stun|turn|turns):([a-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?(?:\\?transport=(udp|tcp))?");
    private static final Pattern LABEL=Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private final String mode,stun,turn,candidate;
    private final byte[] secret;
    private final int seconds;

    public IcePolicy(Environment env) {
        mode=env.getProperty("gateway.ice.mode","local");
        if(!Set.of("local","all","relay").contains(mode)) throw new IllegalArgumentException("ICE 模式无效");
        boolean local=mode.equals("local");
        stun=local?"":validate(env.getProperty("gateway.ice.stun",""),false);
        turn=local?"":validate(env.getProperty("gateway.ice.turn",""),true);
        candidate=local?"127.0.0.1":ipv4(env.getProperty("gateway.ice.candidate","127.0.0.1"));
        seconds=env.getProperty("gateway.ice.credential-seconds",Integer.class,600);
        secret=turn.isEmpty()?new byte[0]:env.getProperty("MJSIP_TURN_SECRET","").getBytes(StandardCharsets.UTF_8);
        if(seconds<60 || seconds>3600 || !turn.isEmpty() && secret.length<32 ||
                mode.equals("relay") && turn.isEmpty())
            throw new IllegalArgumentException("TURN 未配置完整，检查服务、凭据或有效期");
    }

    static String ipv4(String literal) {
        if(literal.matches("[0-9.]{7,15}")) {
            try {
                var ip=InetAddress.getByName(literal);
                if(ip instanceof Inet4Address && literal.equals(ip.getHostAddress()) &&
                        !ip.isAnyLocalAddress() && !ip.isMulticastAddress() && (ip.getAddress()[0]&255)<224)
                    return literal;
            } catch(UnknownHostException ignored) {}
        }
        throw new IllegalArgumentException("ICE 候选必须是可用的 IPv4 字面量");
    }

    private static String validate(String value,boolean relay) {
        if(value.isEmpty()) return value;
        var m=URL.matcher(value);
        if(!m.matches() || relay!=m.group(1).startsWith("turn") || (m.group(3)!=null && Integer.parseInt(m.group(3))>65535)
                || (!relay && m.group(4)!=null) || ("turns".equals(m.group(1)) && "udp".equals(m.group(4))))
            throw new IllegalArgumentException("ICE 服务地址格式无效");
        for(String label:m.group(2).split("\\.",-1)) if(!LABEL.matcher(label).matches())
            throw new IllegalArgumentException("ICE 主机名无效");
        if(m.group(2).matches("[0-9.]+")) ipv4(m.group(2));
        return value;
    }

    public String candidate() {return candidate;}
    public Map<String,Object> capabilities() {
        return Map.of("mode",mode,"stun",!stun.isEmpty(),"turn",!turn.isEmpty(),"mapped",!candidate.equals("127.0.0.1"));
    }

    private String credential(String username) {
        try {
            var mac=Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret,"HmacSHA1"));
            return Base64.getEncoder().encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
        } catch(GeneralSecurityException unavailable) {
            throw new IllegalStateException("TURN 凭据组件不可用");
        }
    }

    public Map<String,Object> configuration() {
        var servers=new ArrayList<Map<String,Object>>();
        if(!stun.isEmpty() && !mode.equals("relay")) servers.add(Map.of("urls",List.of(stun)));
        if(!turn.isEmpty()) {
            String name=(Instant.now().getEpochSecond()+seconds)+":"+UUID.randomUUID();
            servers.add(Map.of("urls",List.of(turn),"username",name,"credential",credential(name)));
        }
        return Map.of("iceTransportPolicy",mode.equals("relay")?"relay":"all","iceServers",List.copyOf(servers));
    }
}
