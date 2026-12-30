package com.remond.speechgateway.direct;

import com.remond.speechgateway.domain.SpeechStatus;
import java.util.concurrent.TimeUnit;

/** 只对已接通并持有本通转人工凭据的浏览器保留有限等待。转接过程和已建立的人工桥独立于业务端。 */
final class BusinessRescue {
    static final long GRACE = TimeUnit.SECONDS.toNanos(30);
    // 本机 UDP 可能先于启动器发现进程退出。只给已接听业务的媒体错误一次短暂的核对窗口。
    static final long CONFIRM = TimeUnit.MILLISECONDS.toNanos(600);
    private boolean lost, checking;
    private long firstError;
    private long waitingSince;

    boolean lost() { return lost; }

    boolean expired(SpeechStatus status, long now, boolean assisting) {
        if (!lost) {
            if (status.state()!=SpeechStatus.State.UNAVAILABLE) {
                checking=false;
                return false;
            }
            if ("active_call_media".equals(status.reason()) || "active_call_standby_lost".equals(status.reason())) {
                if (!checking) {
                    firstError=now;
                    checking=true;
                }
                return now-firstError>=CONFIRM;
            }
            if (!"managed_business_lost".equals(status.reason())) return true;
            lost=true;
            waitingSince=now;
        }
        if (assisting) waitingSince=now;
        return now-waitingSince>=GRACE;
    }
}
