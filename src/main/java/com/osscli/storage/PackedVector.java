/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.osscli.storage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * A passage vector as it is stored: four bytes a dimension.
 *
 * <p>Vectors were stored as JSON text, eighteen characters a dimension. One store held 67,420
 * passage vectors as 542 MB of digits, and every search parsed all of it before it could compare
 * anything -- about nine of the fourteen seconds a search took. The same vectors are 103 MB packed,
 * and reading them is a copy rather than a parse.
 *
 * <p>Single precision is what the embedding model produces; the doubles the rest of the program
 * passes around were widened from floats and lose nothing going back.
 */
public final class PackedVector {

    private PackedVector() {}

    /** The stored form of a vector, or null for no vector. */
    public static byte[] pack(double[] vector) {
        if (vector == null) {
            return null;
        }
        ByteBuffer out = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (double d : vector) {
            out.putFloat((float) d);
        }
        return out.array();
    }

    /** The vector a stored form holds. A length that is not whole floats is a corrupt row, and says so. */
    public static double[] unpack(byte[] stored) {
        if (stored == null) {
            return null;
        }
        if (stored.length % Float.BYTES != 0) {
            throw new IllegalArgumentException("a packed vector of " + stored.length + " bytes is not whole floats");
        }
        ByteBuffer in = ByteBuffer.wrap(stored).order(ByteOrder.LITTLE_ENDIAN);
        double[] out = new double[stored.length / Float.BYTES];
        for (int i = 0; i < out.length; i++) {
            out[i] = in.getFloat();
        }
        return out;
    }
}
