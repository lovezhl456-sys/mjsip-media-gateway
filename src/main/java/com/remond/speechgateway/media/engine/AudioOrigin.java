package com.remond.speechgateway.media.engine;

/** 下游只有 ORIGINAL 可以单独作为近端起声证据。借包解码可能仍回退为解码器 PLC。 */
public enum AudioOrigin { ORIGINAL, PLC, FEC, GAP_SILENCE }
