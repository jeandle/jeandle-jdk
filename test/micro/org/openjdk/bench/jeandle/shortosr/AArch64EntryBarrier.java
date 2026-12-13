/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 */
package org.openjdk.bench.jeandle.shortosr;

// Recognize the disarming patch only for the supported AArch64 prologues.
final class AArch64EntryBarrier {
    private AArch64EntryBarrier() {}

    private static int word(byte[] bytes,int offset) {
        return java.nio.ByteBuffer.wrap(bytes,offset,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
    }

    static int guardPatch(byte[] before,byte[] after,String compiler) {
        boolean c2="c2".equals(compiler);
        if (!c2 && !"jeandle".equals(compiler)) return -1;
        int entry=c2 ? 36 : 20;
        if (before.length!=after.length || before.length<entry+16 || before.length%4!=0) return -1;
        if (word(before,0)!=0xd4200000) return -1;
        for (int i=4;i<20;i+=4) if (word(before,i)!=0xd503201f) return -1;
        if (c2) {
            // C2 places its stack check and aligned small frame before the barrier.
            int allocation=word(before,28), frame=(allocation>>>10)&0xfff;
            if (word(before,20)!=0xd14053e9 || word(before,24)!=0xf900013f
                    || (allocation&0xffc003ff)!=0xd10003ff || frame<16 || frame>512 || frame%16!=0
                    || word(before,32)!=(0xa9007bfd|(((frame-16)/8)<<15))) return -1;
        }
        int load=word(before,entry), branch=word(before,entry+12);
        if ((load&0xff00001f)!=0x18000008 || word(before,entry+4)!=0xb9402389
                || word(before,entry+8)!=0xeb09011f || (branch&0xff00001f)!=0x54000001) return -1;
        int displacement=(load<<8)>>13;
        int guard=entry+displacement*4, stubSize=c2 ? 20 : 28, stub=guard-stubSize;
        if (stub<entry+16 || guard+4>before.length || entry+12+((branch<<8)>>13)*4!=stub) return -1;
        int address=stub+(c2 ? 0 : 4);
        if ((!c2 && (word(before,stub)!=0xf81f0ffe || word(before,guard-8)!=0xf84107fe))
                || (word(before,address)&0xffe0001f)!=0xd2800008
                || (word(before,address+4)&0xffe0001f)!=0xf2a00008
                || (word(before,address+8)&0xffe0001f)!=0xf2c00008
                || word(before,address+12)!=0xd63f0100) return -1;
        int continuation=word(before,guard-4);
        if ((continuation&0xfc000000)!=0x14000000
                || guard-4+((continuation<<6)>>6)*4!=entry+16
                || word(before,guard)!=0 || word(after,guard)!=1) return -1;
        for (int i=0;i<before.length;i++) if ((i<guard || i>=guard+4) && before[i]!=after[i]) return -1;
        return guard;
    }
}
