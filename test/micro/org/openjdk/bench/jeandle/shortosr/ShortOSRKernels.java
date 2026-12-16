/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 */
package org.openjdk.bench.jeandle.shortosr;

public class ShortOSRKernels {
    public static int testReadInt(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i];
        return sum;
    }
    public static long testReadLong(long[] a, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) sum += a[i];
        return sum;
    }
    public static void testWriteInt(int[] a, int n) {
        for (int i = 0; i < n; i++) a[i] = i + 17;
    }
    public static void testWriteLong(long[] a, int n) {
        for (int i = 0; i < n; i++) a[i] = (long) i + 0x1234567800000000L;
    }
    public static int testTwoReadInt(int[] a, int[] b, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i] + b[i];
        return sum;
    }
    public static long testTwoReadLong(long[] a, long[] b, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) sum += a[i] + b[i];
        return sum;
    }
    public static void testTwoWriteInt(int[] a, int[] b, int n) {
        for (int i = 0; i < n; i++) b[i] = a[i] + 3;
    }
    public static void testTwoWriteLong(long[] a, long[] b, int n) {
        for (int i = 0; i < n; i++) b[i] = a[i] + 3L;
    }
}
