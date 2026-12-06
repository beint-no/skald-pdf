package org.skaldpdf.pdf;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.pdf.CosValue.CosArray;
import org.skaldpdf.pdf.CosValue.CosDictionary;
import org.skaldpdf.pdf.CosValue.CosName;
import org.skaldpdf.pdf.CosValue.CosNumber;
import org.skaldpdf.pdf.CosValue.CosStream;
import org.skaldpdf.pdf.CosValue.CosString;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.function.UnaryOperator;

/**
 * Reads files protected by the standard security handler (ISO 32000-2, 7.6.4) that open
 * without a password: the user password is empty and only the owner password restricts
 * use. Files that need a password, public-key handlers and per-stream {@code /Crypt}
 * filters fail closed.
 */
final class StandardDecryption {
    private static final byte[] PASSWORD_PADDING = {
        0x28, (byte) 0xBF, 0x4E, 0x5E, 0x4E, 0x75, (byte) 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56, (byte) 0xFF, (byte) 0xFA,
        0x01, 0x08, 0x2E, 0x2E, 0x00, (byte) 0xB6, (byte) 0xD0, 0x68, 0x3E, (byte) 0x80, 0x2F, 0x0C, (byte) 0xA9,
        (byte) 0xFE, 0x64, 0x53, 0x69, 0x7A
    };
    private static final byte[] AES_SALT = "sAlT".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NO_PASSWORD = new byte[0];

    private enum Method { IDENTITY, RC4, AES }

    private final byte[] fileKey;
    private final boolean keyPerObject;
    private final boolean encryptMetadata;
    private final Method strings;
    private final Method streams;

    private StandardDecryption(byte[] fileKey, boolean keyPerObject, boolean encryptMetadata, Method strings,
                               Method streams) {
        this.fileKey = fileKey;
        this.keyPerObject = keyPerObject;
        this.encryptMetadata = encryptMetadata;
        this.strings = strings;
        this.streams = streams;
    }

    /**
     * Authenticates the empty user password against {@code encrypt}.
     *
     * @param resolve dereferences values of the encryption dictionary, which are never encrypted
     * @throws IllegalArgumentException when the file needs a password or uses unsupported encryption
     */
    static StandardDecryption withoutPassword(CosDictionary encrypt, byte[] documentId,
                                              UnaryOperator<@Nullable CosValue> resolve) {
        require(resolve.apply(encrypt.get("Filter")) instanceof CosName filter && filter.value().equals("Standard"),
            "Unsupported PDF security handler");
        var version = integer(resolve.apply(encrypt.get("V")), 0);
        var revision = integer(resolve.apply(encrypt.get("R")), 0);
        require((version == 1 || version == 2 || version == 4 || version == 5) && revision >= 2 && revision <= 6
            && (version == 5) == (revision >= 5), "Unsupported PDF encryption version");
        var owner = string(resolve.apply(encrypt.get("O")));
        var user = string(resolve.apply(encrypt.get("U")));
        var encryptMetadata = revision < 4
            || !(resolve.apply(encrypt.get("EncryptMetadata")) instanceof CosValue.CosBoolean flag) || flag.value();
        var strings = Method.RC4;
        var streams = Method.RC4;
        if (version >= 4) {
            var filters = resolve.apply(encrypt.get("CF")) instanceof CosDictionary dictionary ? dictionary : null;
            strings = method(filters, resolve.apply(encrypt.get("StrF")), version, resolve);
            streams = method(filters, resolve.apply(encrypt.get("StmF")), version, resolve);
        }
        try {
            byte[] fileKey;
            if (version == 5) {
                require(owner.length >= 48 && user.length >= 48, "Malformed PDF encryption dictionary");
                var userEncryptedKey = string(resolve.apply(encrypt.get("UE")));
                require(userEncryptedKey.length == 32, "Malformed PDF encryption dictionary");
                var validationSalt = Arrays.copyOfRange(user, 32, 40);
                var keySalt = Arrays.copyOfRange(user, 40, 48);
                require(MessageDigest.isEqual(hash(revision, validationSalt), Arrays.copyOf(user, 32)),
                    "Encrypted PDF requires a password");
                var cipher = Cipher.getInstance("AES/CBC/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hash(revision, keySalt), "AES"),
                    new IvParameterSpec(new byte[16]));
                fileKey = cipher.doFinal(userEncryptedKey);
            } else {
                require(owner.length >= 32 && user.length >= 32, "Malformed PDF encryption dictionary");
                var keyLength = switch (version) {
                    case 1 -> 5;
                    case 2 -> integer(resolve.apply(encrypt.get("Length")), 40) / 8;
                    default -> 16;
                };
                require(keyLength >= 5 && keyLength <= 16, "Unsupported PDF encryption key length");
                var permissions = (int) Long.parseLong(number(resolve.apply(encrypt.get("P"))));
                var md5 = MessageDigest.getInstance("MD5");
                md5.update(PASSWORD_PADDING);
                md5.update(owner, 0, 32);
                md5.update(new byte[] {
                    (byte) permissions, (byte) (permissions >> 8), (byte) (permissions >> 16), (byte) (permissions >> 24)
                });
                md5.update(documentId);
                if (revision >= 4 && !encryptMetadata) {
                    md5.update(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
                }
                var digest = md5.digest();
                if (revision >= 3) {
                    for (int round = 0; round < 50; round++) {
                        md5.update(digest, 0, keyLength);
                        digest = md5.digest();
                    }
                }
                fileKey = Arrays.copyOf(digest, keyLength);
                byte[] expected;
                if (revision == 2) {
                    expected = rc4(fileKey, PASSWORD_PADDING);
                } else {
                    md5.update(PASSWORD_PADDING);
                    md5.update(documentId);
                    expected = md5.digest();
                    var roundKey = new byte[keyLength];
                    for (int round = 0; round < 20; round++) {
                        for (int index = 0; index < keyLength; index++) {
                            roundKey[index] = (byte) (fileKey[index] ^ round);
                        }
                        expected = rc4(roundKey, expected);
                    }
                }
                require(MessageDigest.isEqual(expected, Arrays.copyOf(user, expected.length)),
                    "Encrypted PDF requires a password");
            }
            return new StandardDecryption(fileKey, version < 5, encryptMetadata, strings, streams);
        } catch (GeneralSecurityException | NumberFormatException exception) {
            throw new IllegalArgumentException("Malformed PDF encryption dictionary", exception);
        }
    }

    /** Decrypts the strings and stream payload of one indirect object read from the file body. */
    CosValue decrypt(CosValue value, int objectNumber, int generation) {
        return switch (value) {
            case CosString string when strings != Method.IDENTITY ->
                new CosString(decrypt(strings, string.bytes(), objectNumber, generation));
            case CosArray array -> {
                var values = new ArrayList<CosValue>(array.values().size());
                for (var element : array.values()) {
                    values.add(decrypt(element, objectNumber, generation));
                }
                yield new CosArray(values);
            }
            case CosDictionary dictionary -> decryptDictionary(dictionary, objectNumber, generation);
            case CosStream stream -> {
                var dictionary = stream.dictionary();
                // Cross-reference streams are never encrypted (7.5.8.2).
                if (isName(dictionary.get("Type"), "XRef")) {
                    yield stream;
                }
                require(!namesCryptFilter(dictionary.get("Filter")), "Unsupported PDF stream crypt filter");
                var plain = streams == Method.IDENTITY || !encryptMetadata && isName(dictionary.get("Type"), "Metadata");
                yield new CosStream(decryptDictionary(dictionary, objectNumber, generation),
                    plain ? stream.encodedBytes() : decrypt(streams, stream.encodedBytes(), objectNumber, generation));
            }
            default -> value;
        };
    }

    private CosDictionary decryptDictionary(CosDictionary dictionary, int objectNumber, int generation) {
        // A signature's Contents is written after encryption and stays in the clear (7.6.2).
        var signature = dictionary.get("ByteRange") != null;
        var values = new LinkedHashMap<String, CosValue>();
        dictionary.values().forEach((key, value) ->
            values.put(key, signature && key.equals("Contents") ? value : decrypt(value, objectNumber, generation)));
        return new CosDictionary(values);
    }

    private byte[] decrypt(Method method, byte[] data, int objectNumber, int generation) {
        try {
            var key = fileKey;
            if (keyPerObject) {
                var md5 = MessageDigest.getInstance("MD5");
                md5.update(fileKey);
                md5.update(new byte[] {
                    (byte) objectNumber, (byte) (objectNumber >> 8), (byte) (objectNumber >> 16),
                    (byte) generation, (byte) (generation >> 8)
                });
                if (method == Method.AES) {
                    md5.update(AES_SALT);
                }
                key = Arrays.copyOf(md5.digest(), Math.min(fileKey.length + 5, 16));
            }
            if (method == Method.RC4) {
                return rc4(key, data);
            }
            if (data.length == 0) {
                return data;
            }
            require(data.length >= 16 && data.length % 16 == 0, "Malformed encrypted PDF data");
            var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(data, 0, 16));
            return cipher.doFinal(data, 16, data.length - 16);
        } catch (GeneralSecurityException exception) {
            throw new IllegalArgumentException("Malformed encrypted PDF data", exception);
        }
    }

    private static Method method(@Nullable CosDictionary filters, @Nullable CosValue nameValue, int version,
                                 UnaryOperator<@Nullable CosValue> resolve) {
        var name = nameValue instanceof CosName value ? value.value() : "Identity";
        if (name.equals("Identity")) {
            return Method.IDENTITY;
        }
        var filter = filters == null ? null : resolve.apply(filters.get(name));
        require(filter instanceof CosDictionary, "Malformed PDF crypt filter");
        var method = resolve.apply(((CosDictionary) filter).get("CFM")) instanceof CosName value ? value.value() : "None";
        return switch (method) {
            case "None" -> Method.IDENTITY;
            case "V2" -> {
                require(version == 4, "Unsupported PDF crypt filter method");
                yield Method.RC4;
            }
            case "AESV2" -> {
                require(version == 4, "Unsupported PDF crypt filter method");
                yield Method.AES;
            }
            case "AESV3" -> {
                require(version == 5, "Unsupported PDF crypt filter method");
                yield Method.AES;
            }
            default -> throw new IllegalArgumentException("Unsupported PDF crypt filter method");
        };
    }

    /** Hash of the empty password with {@code salt}: Algorithm 2.B for revision 6, plain SHA-256 for revision 5. */
    private static byte[] hash(int revision, byte[] salt) throws GeneralSecurityException {
        return revision == 6
            ? Revision6Encryption.computeHash2B(salt, NO_PASSWORD, null)
            : MessageDigest.getInstance("SHA-256").digest(salt);
    }

    private static byte[] rc4(byte[] key, byte[] data) {
        var state = new int[256];
        for (int index = 0; index < 256; index++) {
            state[index] = index;
        }
        for (int index = 0, other = 0; index < 256; index++) {
            other = (other + state[index] + (key[index % key.length] & 0xFF)) & 0xFF;
            var swap = state[index];
            state[index] = state[other];
            state[other] = swap;
        }
        var result = new byte[data.length];
        for (int position = 0, index = 0, other = 0; position < data.length; position++) {
            index = (index + 1) & 0xFF;
            other = (other + state[index]) & 0xFF;
            var swap = state[index];
            state[index] = state[other];
            state[other] = swap;
            result[position] = (byte) (data[position] ^ state[(state[index] + state[other]) & 0xFF]);
        }
        return result;
    }

    private static boolean namesCryptFilter(@Nullable CosValue filter) {
        return isName(filter, "Crypt")
            || filter instanceof CosArray array && array.values().stream().anyMatch(value -> isName(value, "Crypt"));
    }

    private static boolean isName(@Nullable CosValue value, String expected) {
        return value instanceof CosName name && name.value().equals(expected);
    }

    private static int integer(@Nullable CosValue value, int fallback) {
        return value == null ? fallback : Integer.parseInt(number(value));
    }

    private static String number(@Nullable CosValue value) {
        require(value instanceof CosNumber, "Malformed PDF encryption dictionary");
        return ((CosNumber) value).lexicalValue();
    }

    private static byte[] string(@Nullable CosValue value) {
        require(value instanceof CosString, "Malformed PDF encryption dictionary");
        return ((CosString) value).bytes();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
