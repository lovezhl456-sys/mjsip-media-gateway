package com.remond.speechgateway.sip;

import com.remond.speechgateway.sip.relay.RelayHub;
import java.nio.file.Path;

/** 独立启动的 9989 媒体接续入口。业务端 SIP、RTP 和模型服务依旧只绑定回环地址。 */
public final class DirectRelay {
    private DirectRelay() {}
    public static void main(String[] args) throws Exception {
        if (args.length!=1) throw new IllegalArgumentException("Pass the dedicated identity directory");
        try (var hub=new RelayHub(Path.of(args[0]),(id,out)->
                new ActiveCallPeer(15980,"9989",id,null,false,out,null,null,false))) {
            Runtime.getRuntime().addShutdownHook(new Thread(hub::close,"close-media-relay"));
            hub.listen();
        }
    }
}
