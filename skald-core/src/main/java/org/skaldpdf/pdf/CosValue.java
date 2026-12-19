package org.skaldpdf.pdf;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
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
        private final byte[] encodedBytes;

        CosStream(CosDictionary dictionary, byte[] encodedBytes) {
            this(dictionary, encodedBytes, true);
        }

        static CosStream fromOwned(CosDictionary dictionary, byte[] encodedBytes) {
            return new CosStream(dictionary, encodedBytes, false);
        }

        private CosStream(CosDictionary dictionary, byte[] encodedBytes, boolean copy) {
            this.dictionary = Objects.requireNonNull(dictionary, "dictionary");
            Objects.requireNonNull(encodedBytes, "encodedBytes");
            this.encodedBytes = copy ? encodedBytes.clone() : encodedBytes;
        }

        CosDictionary dictionary() {
            return dictionary;
        }

        byte[] encodedBytes() {
            return encodedBytes.clone();
        }

        int encodedLength() {
            return encodedBytes.length;
        }

        // Internal sinks consume the immutable payload without an intermediate copy.
        // Keep encodedBytes() defensive for callers that need a mutable array.
        void setInflaterInput(Inflater inflater) {
            inflater.setInput(encodedBytes);
        }

        int deflateLevelHint() {
            if (encodedBytes.length < 2) {
                return -1;
            }
            var cmf = encodedBytes[0] & 0xff;
            var flg = encodedBytes[1] & 0xff;
            return (cmf & 0x0f) == 8 && ((cmf << 8) | flg) % 31 == 0 ? flg >>> 6 : -1;
        }

        void writeEncodedTo(ByteArrayOutputStream output) {
            output.writeBytes(encodedBytes);
        }

        void updateEncodedDigest(MessageDigest digest) {
            digest.update(encodedBytes);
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
