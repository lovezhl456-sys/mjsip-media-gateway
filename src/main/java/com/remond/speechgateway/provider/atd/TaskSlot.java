package com.remond.speechgateway.provider.atd;

/** 某一次提交产生的字段值。历史回退和覆盖判断只读取该快照。 */
record TaskSlot(String value, long version, String previous) {}
