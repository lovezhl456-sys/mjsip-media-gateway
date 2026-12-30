package com.remond.speechgateway.provider.atd;

import java.util.Locale;
import java.util.regex.Pattern;

/** 只标记口头核对和明确的就地改量。字段值仍是来电人的话，不能当成已下单。 */
record RequestDetails(boolean pickup, String correction) {
    private static final Pattern REQUEST=Pattern.compile("外带|打包|自取|取餐|点单|点餐|\\b(?:take ?out|take ?away|pickup (?:order|time)|for pick ?up|(?:order|ordered) (?:my |a |the |some )?(?:food|breakfast|lunch|dinner|meal)|my order|what (?:we|i) ordered|place (?:an |my )?order)\\b");
    private static final Pattern DENY=Pattern.compile("不要|取消|不需要|\\b(?:never|cancel|no longer|don'?t|do not|not|minus|negative)\\b");
    private static final String COUNT="(?:[1-9][0-9]?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)";
    private static final String UNIT="(?:bag|box|bottle|carton|can|pack|packet|case|cup|pair|package|serving|piece)";
    private static final Pattern CORRECTION=Pattern.compile(
            "\\b"+COUNT+" ("+UNIT+")(?:s|es)? of ([a-z]{2,20}(?:[ -][a-z]{2,20}){0,2}?)"
            +"[ ,.!?-]+(?:wait|sorry|actually|correction|i mean|make (?:that|it))"
            +"[ ,.!?-]+(?:make (?:it|that) )?("+COUNT+") \\1(?:s|es)?\\b"
            +"(?=$|[,!.?]| (?:and|then|instead|please|but|also)\\b)");
    private static final Pattern ZH_CORRECTION=Pattern.compile(
            "[一两二三四五六七八九十0-9]{1,2}([袋盒包套瓶罐件份杯箱])([\\p{IsHan}]{1,8}?)[，。 ,]*"
            +"(?:等一下|说错了|不对|改成|改为)[，。 ,]*(?:改成|改为|要)?([一两二三四五六七八九十0-9]{1,2})\\1"
            +"(?=$|[，。,！!？?]|再|另外|还有|就行)");
    private static final RequestDetails EMPTY=new RequestDetails(false,"");

    static RequestDetails of(String raw, boolean priorPickup,TurnIntent intent) {
        if (intent==TurnIntent.CANCEL) return EMPTY;
        String s=raw.toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
        boolean pickup=(priorPickup && intent!=TurnIntent.SWITCH) || REQUEST.matcher(s).find();
        var en=CORRECTION.matcher(s);
        var zh=ZH_CORRECTION.matcher(s);
        String change="";
        if (en.find() && positive(s,en.start(),en.end())) {
            change=en.group(2)+" = "+en.group(3)+" "+en.group(1);
            if (en.find() || zh.find()) change="";
        } else if (zh.find() && positive(s,zh.start(),zh.end())) {
            change=zh.group(2)+" = "+zh.group(3)+zh.group(1);
            if (zh.find()) change="";
        }
        if (!pickup && change.isEmpty())return EMPTY;
        return new RequestDetails(pickup,change);
    }

    private static boolean positive(String s,int start,int end) {
        String before=s.substring(Math.max(0,start-30),start);
        if (DENY.matcher(before).find() || before.endsWith("-"))return false;
        String tail=s.substring(end).stripLeading();
        return !tail.matches("^(?:or |to |[–-]|或者|或).*");
    }
}
