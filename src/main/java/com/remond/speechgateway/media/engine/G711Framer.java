package com.remond.speechgateway.media.engine;

import java.util.TreeMap;

/** 直接写入唯一的播放队列。每个槽的两位标记分别对应前后 10 ms，迟到半包也受同一播放游标约束。 */
final class G711Framer {
    static final int HALF=80, FRAME=160;
    private long anchor;
    private int previousSize=FRAME;
    private long folded, clipped;

    G711Framer(long anchor) {this.anchor=anchor;}
    static boolean supported(int samples) {return samples>=HALF && samples<=320 && samples%HALF==0;}

    boolean aligned(long stamp) {return (stamp-anchor)%HALF==0;}
    boolean jump(long stamp,long previous,boolean gapAllowed) {
        return !aligned(stamp) || (stamp>previous+previousSize && gapAllowed);
    }

    void align(long stamp) {anchor=stamp;}
    void latest(int size) {previousSize=size;}
    long slot(long stamp) {return stamp-Math.floorMod(stamp-anchor,FRAME);}

    boolean insert(TreeMap<Long,Arrival> pending,Arrival packet,long stamp,long next) {
        boolean changed=false;
        for(int p=0;p<packet.data().length;p+=HALF) {
            long start=slot(stamp+p);
            if(start<next) {clipped++;continue;}
            int offset=(int)(stamp+p-start);
            int bit=offset==0?1:2;
            Arrival before=pending.get(start);
            if(before!=null && (before.halves()&bit)!=0) continue;
            byte[] data=before==null?new byte[FRAME]:before.data();
            System.arraycopy(packet.data(),p,data,offset,HALF);
            int mask=before==null?bit:before.halves()|bit;
            if(mask==3) folded++;
            pending.put(start,new Arrival(packet.ssrc(),packet.sequence(),start,packet.marker(),data,packet.at(),mask));
            changed=true;
        }
        return changed;
    }

    long complete(){return folded;}
    long lateHalves(){return clipped;}
}
