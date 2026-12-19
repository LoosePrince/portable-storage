package com.portablestorage.storage.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

/**
 * {@link BinaryTagList} 的线格式契约。
 *
 * <p>它必须与 {@link ListTag} 的二进制格式完全一致，否则旧存档/新存档之间无法互读。
 * 这里用“同一批条目分别用 ListTag 与 BinaryTagList 写出，比较字节”来钉死这一点。
 */
class BinaryTagListTest {
    @Test
    void binaryEncodingMatchesListTagByteForByte() throws IOException {
        List<CompoundTag> entries = List.of(entry(1, "stone"), entry(2, "dirt"), entry(3, "仓库"));
        ListTag list = new ListTag();
        entries.forEach(list::add);

        java.io.ByteArrayOutputStream expectedBytes = new java.io.ByteArrayOutputStream();
        list.write(new java.io.DataOutputStream(expectedBytes));

        byte[] actual = BinaryTagList.encode(entries.size(), entries::get);

        assertArrayEquals(expectedBytes.toByteArray(), actual,
                "BinaryTagList 必须与 ListTag 的线格式完全一致，否则存档无法互相读取");
    }

    @Test
    void emptyListUsesEndElementTypeLikeVanilla() throws IOException {
        byte[] bytes = BinaryTagList.encode(0, index -> {
            throw new AssertionError("空列表不应该生成任何条目");
        });

        java.io.ByteArrayOutputStream expectedBytes = new java.io.ByteArrayOutputStream();
        new ListTag().write(new java.io.DataOutputStream(expectedBytes));

        assertArrayEquals(expectedBytes.toByteArray(), bytes);
        assertTrue(BinaryTagList.decodeAll(bytes).isEmpty());
    }

    @Test
    void roundTripPreservesEveryEntryInOrder() throws IOException {
        List<CompoundTag> entries = List.of(entry(10, "a"), entry(20, "b"), entry(30, "c"));
        byte[] bytes = BinaryTagList.encode(entries.size(), entries::get);

        List<CompoundTag> decoded = BinaryTagList.decodeAll(bytes);

        assertEquals(entries.size(), decoded.size());
        for (int i = 0; i < entries.size(); i++) {
            assertEquals(entries.get(i).getInt("id").orElseThrow(), decoded.get(i).getInt("id").orElseThrow());
            assertEquals(entries.get(i).getString("name").orElseThrow(), decoded.get(i).getString("name").orElseThrow());
        }
    }

    @Test
    void corruptedCountIsRejectedInsteadOfAllocatingHugeList() {
        byte[] bytes = new byte[] { 10, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF };
        assertThrows(IOException.class, () -> BinaryTagList.decodeAll(bytes));
    }

    private static CompoundTag entry(int id, String name) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("id", id);
        tag.putString("name", name);
        return tag;
    }
}
