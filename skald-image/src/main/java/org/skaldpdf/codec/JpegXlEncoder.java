package org.skaldpdf.codec;

import org.skaldpdf.image.ImageData;
import org.skaldpdf.image.ImageEncoding;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Objects;

/** Reference libjxl encoding; no CLI or JNI dependency. */
final class JpegXlEncoder {
    private static final int MAXIMUM_ENCODED_BYTES = 32 * 1024 * 1024;
    private static final byte[] ICC_PROFILE_PREFIX =
            "ICC_PROFILE\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static final class Library {
        private static final java.util.Optional<SymbolLookup> VALUE = NativeLibraries.jxl();
        private static final MethodHandle CREATE;
        private static final MethodHandle DESTROY;
        private static final MethodHandle SETTINGS_CREATE;
        private static final MethodHandle SET_OPTION;
        private static final MethodHandle SET_LOSSLESS;
        private static final MethodHandle SET_DISTANCE;
        private static final MethodHandle ADD_JPEG_FRAME;
        private static final MethodHandle ADD_IMAGE_FRAME;
        private static final MethodHandle PROCESS_OUTPUT;
        private static final MethodHandle CLOSE_INPUT;
        private static final MethodHandle INIT_BASIC_INFO;
        private static final MethodHandle SET_BASIC_INFO;
        private static final MethodHandle SET_SRGB;
        private static final MethodHandle SET_COLOR_ENCODING;
        private static final MethodHandle STORE_JPEG_METADATA;

        static {
            if (VALUE.isEmpty()) {
                CREATE = DESTROY = SETTINGS_CREATE = SET_OPTION = SET_LOSSLESS = SET_DISTANCE =
                        ADD_JPEG_FRAME = ADD_IMAGE_FRAME = PROCESS_OUTPUT = CLOSE_INPUT =
                                INIT_BASIC_INFO = SET_BASIC_INFO = SET_SRGB = SET_COLOR_ENCODING =
                                        STORE_JPEG_METADATA = null;
            } else {
                var lib = VALUE.get();
                CREATE = call(lib, "JxlEncoderCreate",
                        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                DESTROY = call(lib, "JxlEncoderDestroy",
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                SETTINGS_CREATE = call(lib, "JxlEncoderFrameSettingsCreate",
                        FunctionDescriptor.of(
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                SET_OPTION = call(lib, "JxlEncoderFrameSettingsSetOption",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_LONG));
                SET_LOSSLESS = call(lib, "JxlEncoderSetFrameLossless",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                SET_DISTANCE = call(lib, "JxlEncoderSetFrameDistance",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT));
                ADD_JPEG_FRAME = call(lib, "JxlEncoderAddJPEGFrame",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_LONG));
                ADD_IMAGE_FRAME = call(lib, "JxlEncoderAddImageFrame",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_LONG));
                PROCESS_OUTPUT = call(lib, "JxlEncoderProcessOutput",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS));
                CLOSE_INPUT = call(lib, "JxlEncoderCloseInput",
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                INIT_BASIC_INFO = call(lib, "JxlEncoderInitBasicInfo",
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                SET_BASIC_INFO = call(lib, "JxlEncoderSetBasicInfo",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                SET_SRGB = call(lib, "JxlColorEncodingSetToSRGB",
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                SET_COLOR_ENCODING = call(lib, "JxlEncoderSetColorEncoding",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                STORE_JPEG_METADATA = call(lib, "JxlEncoderStoreJPEGMetadata",
                        FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            }
        }
    }

    private JpegXlEncoder() {}

    static ImageData encode(ImageData image, JpegXlOptions options) {
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(options, "options");
        if (!NativeImages.jpegXlEncodingAvailable())
            throw new IllegalStateException("JPEG XL encoding requires libjxl 0.11+");
        if (image.alpha() != null || image.jpegXl()) {
            throw new IllegalArgumentException(
                    "Encode opaque raster/JPEG input; keep PDF alpha as a separate soft mask");
        }
        if ((long) image.width() * image.height() > 20_000_000L) {
            throw new IllegalArgumentException("JPEG XL encoding exceeds the 20 MP limit");
        }
        if (image.jpeg() && embeddedIcc(image.samples())) {
            throw new IllegalArgumentException(
                    "Experimental JPEG XL PDF encoding preserves JPEGs with embedded ICC profiles"
                            + " unchanged");
        }
        var jpeg = image.jpeg() && options.distance() == 0;
        if (image.jpeg() && !jpeg) {
            image = RasterImages.decodeSamples(image);
        }
        if (!jpeg && image.encoding() != ImageEncoding.RAW) {
            throw new IllegalArgumentException("Expected raster samples");
        }
        if (Library.VALUE.isEmpty()) {
            throw new IllegalStateException("libjxl is unavailable");
        }
        byte[] encoded;
        try (var arena = Arena.ofConfined();
                var memory = new NativeAllocationBudget(arena, 512L * 1024 * 1024)) {
            var encoder = (MemorySegment) Library.CREATE.invokeExact(memory.manager());
            if (encoder.equals(MemorySegment.NULL))
                throw new IllegalStateException("Cannot allocate JPEG XL encoder");
            try {
                var settings =
                        (MemorySegment) Library.SETTINGS_CREATE.invokeExact(encoder, MemorySegment.NULL);
                if (settings.equals(MemorySegment.NULL))
                    throw new IllegalStateException("Cannot allocate JPEG XL settings");
                check((int) Library.SET_OPTION.invokeExact(settings, 0, (long) options.effort()));
                if (!jpeg) {
                    var info = arena.allocate(256, 8);
                    Library.INIT_BASIC_INFO.invokeExact(info);
                    info.set(ValueLayout.JAVA_INT, 4, image.width());
                    info.set(ValueLayout.JAVA_INT, 8, image.height());
                    info.set(ValueLayout.JAVA_INT, 12, 8);
                    info.set(ValueLayout.JAVA_INT, 36, options.distance() == 0 ? 1 : 0);
                    info.set(ValueLayout.JAVA_INT, 52, image.components());
                    check((int) Library.SET_BASIC_INFO.invokeExact(encoder, info));
                    var encoding = arena.allocate(256, 8);
                    Library.SET_SRGB.invokeExact(encoding, image.components() == 1 ? 1 : 0);
                    check((int) Library.SET_COLOR_ENCODING.invokeExact(encoder, encoding));
                    check((int) Library.SET_DISTANCE.invokeExact(settings, options.distance()));
                    check((int) Library.SET_LOSSLESS.invokeExact(settings, options.distance() == 0 ? 1 : 0));
                } else {
                    // Preserve JPEG reconstruction metadata in the container so djxl can
                    // reconstruct the exact original JPEG without another lossy generation.
                    check((int) Library.STORE_JPEG_METADATA.invokeExact(encoder, 1));
                }
                var samples = image.samples();
                var input = arena.allocateFrom(ValueLayout.JAVA_BYTE, samples);
                if (jpeg) {
                    check((int) Library.ADD_JPEG_FRAME.invokeExact(settings, input, (long) samples.length));
                } else {
                    var format = arena.allocate(24, 8);
                    format.set(ValueLayout.JAVA_INT, 0, image.components());
                    format.set(ValueLayout.JAVA_INT, 4, 2); // JXL_TYPE_UINT8
                    check(
                            (int)
                                    Library.ADD_IMAGE_FRAME.invokeExact(
                                            settings, format, input, (long) samples.length));
                }
                Library.CLOSE_INPUT.invokeExact(encoder);
                var buffer = arena.allocate(8192);
                var chunk = new byte[8192];
                var next = arena.allocate(ValueLayout.ADDRESS);
                var available = arena.allocate(ValueLayout.JAVA_LONG);
                var output = new ByteArrayOutputStream();
                while (true) {
                    next.set(ValueLayout.ADDRESS, 0, buffer);
                    available.set(ValueLayout.JAVA_LONG, 0, 8192L);
                    var result = (int) Library.PROCESS_OUTPUT.invokeExact(encoder, next, available);
                    var written = 8192 - Math.toIntExact(available.get(ValueLayout.JAVA_LONG, 0));
                    if (written > MAXIMUM_ENCODED_BYTES - output.size()) {
                        throw new IllegalArgumentException("JPEG XL encoded-size limit exceeded");
                    }
                    if (written > 0) {
                        MemorySegment.copy(buffer, ValueLayout.JAVA_BYTE, 0, chunk, 0, written);
                        output.write(chunk, 0, written);
                    }
                    if (result == 0) break;
                    if (result != 2 || written == 0)
                        throw new IllegalStateException("JPEG XL encoding failed");
                }
                encoded = output.toByteArray();
            } finally {
                Library.DESTROY.invokeExact(encoder);
            }
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Native JPEG XL encoding failed", failure);
        }
        return ImageData.fromExperimentalJpegXl(encoded);
    }

    private static boolean embeddedIcc(byte[] jpeg) {
        for (int position = 2; position + 3 < jpeg.length; ) {
            if ((jpeg[position++] & 255) != 255) return true;
            while (position < jpeg.length && (jpeg[position] & 255) == 255) position++;
            if (position >= jpeg.length) return true;
            var marker = jpeg[position++] & 255;
            if (marker == 0xda || marker == 0xd9) return false;
            if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd8) continue;
            if (position + 1 >= jpeg.length) return true;
            var length = (jpeg[position] & 255) * 256 + (jpeg[position + 1] & 255);
            if (length < 2 || length > jpeg.length - position) return true;
            if (marker == 0xe2 && length >= ICC_PROFILE_PREFIX.length + 2) {
                boolean matches = true;
                for (int i = 0; i < ICC_PROFILE_PREFIX.length; i++)
                    matches &= jpeg[position + 2 + i] == ICC_PROFILE_PREFIX[i];
                if (matches) return true;
            }
            position += length;
        }
        return false;
    }

    private static void check(int status) {
        if (status != 0) throw new IllegalStateException("libjxl encoder status " + status);
    }

    private static MethodHandle call(SymbolLookup lib, String name, FunctionDescriptor descriptor) {
        return Linker.nativeLinker()
                .downcallHandle(
                        lib.find(name)
                                .orElseThrow(() ->
                                        new IllegalStateException("Missing libjxl symbol " + name)),
                        descriptor);
    }
}
