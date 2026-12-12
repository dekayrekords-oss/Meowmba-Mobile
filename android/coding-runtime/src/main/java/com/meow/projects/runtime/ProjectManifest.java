package com.meow.projects.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Substitutes the identity of the bundled, precompiled Android shell. */
final class ProjectManifest {
    private static final int XML = 0x0003;
    private static final int STRING_POOL = 0x0001;
    private static final int START_ELEMENT = 0x0102;
    private static final int UTF8_FLAG = 0x0100;
    private static final int SORTED_FLAG = 0x0001;
    private static final String TEMPLATE_PACKAGE = "com.meow.projects.template";
    private static final String TEMPLATE_LABEL = "Meow Project Template";
    static final String SHELL_ACTIVITY = "com.meow.projects.shell.ProjectActivity";

    static byte[] forProject(byte[] manifest, String packageName, String label, String activity, int revision) {
        ByteBuffer input = ByteBuffer.wrap(manifest).order(ByteOrder.LITTLE_ENDIAN);
        int pool = unsignedShort(input, 2);
        if (unsignedShort(input, 0) != XML || input.getInt(4) != manifest.length
            || unsignedShort(input, pool) != STRING_POOL || input.getInt(pool + 12) != 0) {
            throw new IllegalArgumentException("The Android app template is invalid.");
        }

        int header = unsignedShort(input, pool + 2);
        int oldSize = input.getInt(pool + 4);
        int count = input.getInt(pool + 8);
        int flags = input.getInt(pool + 16);
        int start = input.getInt(pool + 20);
        boolean utf8 = (flags & UTF8_FLAG) != 0;
        String[] names = new String[count];
        int[] offsets = new int[count];
        ByteArrayOutputStream strings = new ByteArrayOutputStream();
        int replaced = 0;
        for (int index = 0; index < count; index++) {
            input.position(pool + start + input.getInt(pool + header + index * 4));
            String name = readString(input, utf8);
            if (name.equals(TEMPLATE_PACKAGE)) {
                name = packageName;
                replaced++;
            } else if (name.equals(TEMPLATE_LABEL)) {
                name = label;
                replaced++;
            } else if (name.equals(SHELL_ACTIVITY)) {
                name = activity;
                replaced++;
            }
            names[index] = name;
            offsets[index] = strings.size();
            writeString(strings, name, utf8);
        }
        if (replaced != 3) throw new IllegalArgumentException("The template identity is missing.");
        while (strings.size() % 4 != 0) strings.write(0);

        int stringsOffset = header + count * 4;
        int newSize = stringsOffset + strings.size();
        ByteBuffer output = ByteBuffer.allocate(manifest.length - oldSize + newSize).order(ByteOrder.LITTLE_ENDIAN);
        output.put(manifest, 0, pool + header);
        output.putInt(4, output.capacity());
        output.putInt(pool + 4, newSize);
        output.putInt(pool + 16, flags & ~SORTED_FLAG);
        output.putInt(pool + 20, stringsOffset);
        for (int offset : offsets) output.putInt(offset);
        output.put(strings.toByteArray());
        output.put(manifest, pool + oldSize, manifest.length - pool - oldSize);
        updateVersionCode(output, names, pool + newSize, revision);
        return output.array();
    }

    private static void updateVersionCode(ByteBuffer buffer, String[] names, int first, int revision) {
        for (int chunk = first; chunk + 8 <= buffer.capacity(); chunk += buffer.getInt(chunk + 4)) {
            int size = buffer.getInt(chunk + 4);
            if (size < 8 || size > buffer.capacity() - chunk) break;
            if (unsignedShort(buffer, chunk) != START_ELEMENT) continue;
            int element = chunk + unsignedShort(buffer, chunk + 2);
            if (!names[buffer.getInt(element + 4)].equals("manifest")) continue;
            int start = element + unsignedShort(buffer, element + 8);
            int attributeSize = unsignedShort(buffer, element + 10);
            int count = unsignedShort(buffer, element + 12);
            for (int index = 0; index < count; index++) {
                int attribute = start + index * attributeSize;
                if (names[buffer.getInt(attribute + 4)].equals("versionCode")) {
                    buffer.putInt(attribute + 8, -1);
                    buffer.putInt(attribute + 16, revision);
                    return;
                }
            }
        }
        throw new IllegalArgumentException("The template version is missing.");
    }

    private static String readString(ByteBuffer buffer, boolean utf8) {
        int count = utf8 ? readUtf8Length(buffer) : readUtf16Length(buffer);
        byte[] characters = new byte[utf8 ? readUtf8Length(buffer) : count * 2];
        buffer.get(characters);
        return new String(characters, utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE);
    }

    private static void writeString(ByteArrayOutputStream out, String value, boolean utf8) {
        byte[] data = value.getBytes(utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE);
        if (utf8) {
            writeUtf8Length(out, value.length());
            writeUtf8Length(out, data.length);
        } else {
            if (value.length() >= 0x8000) writeShort(out, (value.length() >> 16) | 0x8000);
            writeShort(out, value.length());
        }
        out.write(data, 0, data.length);
        out.write(0);
        if (!utf8) out.write(0);
    }

    private static int readUtf8Length(ByteBuffer buffer) {
        int length = Byte.toUnsignedInt(buffer.get());
        return (length & 0x80) != 0 ? ((length & 0x7f) << 8) | Byte.toUnsignedInt(buffer.get()) : length;
    }

    private static int readUtf16Length(ByteBuffer buffer) {
        int length = Short.toUnsignedInt(buffer.getShort());
        return (length & 0x8000) != 0 ? ((length & 0x7fff) << 16) | Short.toUnsignedInt(buffer.getShort()) : length;
    }

    private static void writeUtf8Length(ByteArrayOutputStream out, int length) {
        if (length >= 0x80) out.write(0x80 | (length >> 8));
        out.write(length);
    }

    private static int unsignedShort(ByteBuffer buffer, int offset) {
        return Short.toUnsignedInt(buffer.getShort(offset));
    }

    private static void writeShort(ByteArrayOutputStream out, int number) {
        out.write(number);
        out.write(number >> 8);
    }
}
