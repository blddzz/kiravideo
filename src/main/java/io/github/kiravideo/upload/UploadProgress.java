package io.github.kiravideo.upload;

import io.github.kiravideo.infra.storage.ObjectStorage;

import java.util.List;

record UploadProgress(int confirmedParts, int totalParts, long confirmedBytes) {

    static byte[] bitmap(UploadSession session, List<ObjectStorage.Part> confirmed) {
        byte[] bits = new byte[Math.ceilDiv(session.partCount(), Byte.SIZE)];
        for (var part : confirmed) {
            int offset = part.partNumber() - 1;
            bits[offset / Byte.SIZE] |= (byte) mask(offset);
        }
        return bits;
    }

    static UploadProgress from(UploadSession session, byte[] bitmap) {
        int count = 0;
        long bytes = 0;
        for (int offset = 0; offset < session.partCount(); offset++) {
            if ((bitmap[offset / Byte.SIZE] & mask(offset)) != 0) {
                count++;
                bytes += session.partLength(offset + 1);
            }
        }
        return new UploadProgress(count, session.partCount(), bytes);
    }

    private static int mask(int offset) {
        // Redis offsets start at the most significant bit of each byte.
        return 0x80 >>> (offset % Byte.SIZE);
    }
}
