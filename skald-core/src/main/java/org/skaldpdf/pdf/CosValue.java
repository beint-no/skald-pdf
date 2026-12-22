package org.skaldpdf.pdf;

import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.Inflater;

sealed interface CosValue {
    record CosNull() implements CosValue {
    }

    record CosBoolean(boolean value) implements CosValue {
    }

    record CosNumber(String lexicalValue) implements CosValue {
    }

    record CosName(String value) implements CosValue {
    }

    record CosString(byte[] bytes) implements CosValue {
        public CosString {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    record CosArray(List<CosValue> values) implements CosValue {
        public CosArray {
            values = List.copyOf(values);
        }
    }

    record CosDictionary(Map<String, CosValue> values) implements CosValue {
        public CosDictionary {
            values = Map.copyOf(values);
        }

        @Nullable CosValue get(String name) {
            return values.get(name);
        }
    }

    final class CosStream implements CosValue {
        private final CosDictionary dictionary;
        private final byte[] source;
        private final int offset;
        private final int length;

        CosStream(CosDictionary dictionary, byte[] encodedBytes) {
            this(dictionary, encodedBytes.clone(), 0, encodedBytes.length);
        }

        static CosStream fromOwned(CosDictionary dictionary, byte[] encodedBytes) {
            return new CosStream(dictionary, encodedBytes, 0, encodedBytes.length);
        }

        /** A stream whose payload stays in {@code source}, which must never change. */
        static CosStream view(CosDictionary dictionary, byte[] source, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, source.length);
            return new CosStream(dictionary, source, offset, length);
        }

        private CosStream(CosDictionary dictionary, byte[] source, int offset, int length) {
            this.dictionary = Objects.requireNonNull(dictionary, "dictionary");
            this.source = source;
            this.offset = offset;
            this.length = length;
        }

        CosDictionary dictionary() {
            return dictionary;
        }

        byte[] encodedBytes() {
            return Arrays.copyOfRange(source, offset, offset + length);
        }

        int encodedLength() {
            return length;
        }

        // Internal sinks consume the immutable payload without an intermediate copy.
        // Keep encodedBytes() defensive for callers that need a mutable array.
        void setInflaterInput(Inflater inflater) {
            inflater.setInput(source, offset, length);
        }

        int deflateLevelHint() {
            if (length < 2) {
                return -1;
            }
            var cmf = source[offset] & 0xff;
            var flg = source[offset + 1] & 0xff;
            return (cmf & 0x0f) == 8 && ((cmf << 8) | flg) % 31 == 0 ? flg >>> 6 : -1;
        }

        ByteBuffer encodedBuffer() {
            return ByteBuffer.wrap(source, offset, length).asReadOnlyBuffer();
        }

        void updateEncodedDigest(MessageDigest digest) {
            digest.update(source, offset, length);
        }
    }

    record CosReference(int objectNumber, int generation) implements CosValue {
        public CosReference {
            if (objectNumber <= 0 || generation < 0) {
                throw new IllegalArgumentException("Invalid PDF object reference");
            }
        }
    }
}
