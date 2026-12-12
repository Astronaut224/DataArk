package com.dataark.server.reconcile;

/**
 * 核对专用的紧凑键索引（开放寻址、无装箱）。
 *
 * <p>为什么不用 {@code HashMap<String, ScannedRow>}：核对的内存峰值由「保留多少个键」线性决定
 * （千万级表分段核对时单片段可达 50 万键），而 {@code HashMap} 的每个条目要额外付出
 * 节点对象（约 32 B）+ 表槽位，还要把整行（键文本 + 行哈希 + <b>全部列值</b>）一起留住。
 * 这里只存「键文本引用 + 行哈希引用」，把单键常驻压到「两个字符串本体 + 约 12 B」，
 * 列值不再逐行常驻（只在样本需要的少数几行上取，见 {@link StreamingComparison}）。
 *
 * <p>为什么保留字符串做精确比较而不只存哈希：**核对结论必须可解释且精确**。
 * 只存 64 位哈希时，两个不同的键存在碰撞概率，而碰撞会让核对把「键集合不一致」报成一致——
 * 这正是核对最不能犯的错误（静默漏报）。字符串相等是精确判定，不依赖概率。
 *
 * <p>线性探测 + 负载因子 0.6：容量取 2 的幂，{@code index & (capacity - 1)} 定位。
 * 不支持删除（核对只需要插入/查询/遍历）。
 */
final class CompactKeyIndex {

    /** 槽位负载上限：超过就扩容（0.6 是探测次数与内存的折中）。 */
    private static final double LOAD_FACTOR = 0.6;

    private String[] keys;
    private String[] hashes;
    /** 是否被「源端匹配到」标记（用于统计多余键），与 keys 同下标。 */
    private boolean[] matched;
    private int[] hashCodes;
    private int size;
    private int mask;

    CompactKeyIndex() {
        this(1 << 10);
    }

    CompactKeyIndex(int expected) {
        int capacity = 1;
        while (capacity < expected / LOAD_FACTOR) {
            capacity <<= 1;
        }
        allocate(capacity);
    }

    private void allocate(int capacity) {
        keys = new String[capacity];
        hashes = new String[capacity];
        matched = new boolean[capacity];
        hashCodes = new int[capacity];
        mask = capacity - 1;
        size = 0;
    }

    int size() {
        return size;
    }

    /** 槽位数量（统计用）。 */
    int capacity() {
        return keys.length;
    }

    /**
     * 放入一个键。
     *
     * @return true 表示这是一个**新键**；false 表示键已存在（重复键，调用方需决定语义）
     */
    boolean put(String key, String rowHash) {
        if ((size + 1) > keys.length * LOAD_FACTOR) {
            rehash();
        }
        return putInternal(key, rowHash);
    }

    private boolean putInternal(String key, String rowHash) {
        int slot = slotOf(key);
        while (true) {
            String current = keys[slot];
            if (current == null) {
                keys[slot] = key;
                hashes[slot] = rowHash;
                hashCodes[slot] = key.hashCode();
                matched[slot] = false;
                size++;
                return true;
            }
            if (current.equals(key)) {
                // 重复键：保留最后一次写入（与原实现 map.put 的"后写覆盖"一致）
                hashes[slot] = rowHash;
                return false;
            }
            slot = (slot + 1) & mask;
        }
    }

    boolean containsKey(String key) {
        return slotIndexOf(key) >= 0;
    }

    /** 该键的行哈希；键不存在返回 {@code null}。 */
    String hashOf(String key) {
        int slot = slotIndexOf(key);
        return slot < 0 ? null : hashes[slot];
    }

    /** 标记该键「在源端出现过」（用于区分多余键）。 */
    void markMatched(String key) {
        int slot = slotIndexOf(key);
        if (slot >= 0) {
            matched[slot] = true;
        }
    }

    boolean isMatched(String key) {
        int slot = slotIndexOf(key);
        return slot >= 0 && matched[slot];
    }

    /** 遍历全部键（顺序为槽位顺序，不保证与插入顺序一致）。 */
    void forEach(KeyVisitor visitor) {
        for (int slot = 0; slot < keys.length; slot++) {
            if (keys[slot] != null) {
                visitor.visit(keys[slot], hashes[slot], matched[slot]);
            }
        }
    }

    private int slotOf(String key) {
        int hash = key.hashCode();
        return (hash ^ (hash >>> 16)) & mask;
    }

    private int slotIndexOf(String key) {
        int slot = slotOf(key);
        int hash = key.hashCode();
        while (true) {
            String current = keys[slot];
            if (current == null) {
                return -1;
            }
            if (hashCodes[slot] == hash && current.equals(key)) {
                return slot;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehash() {
        String[] oldKeys = keys;
        String[] oldHashes = hashes;
        boolean[] oldMatched = matched;
        allocate(keys.length << 1);
        for (int slot = 0; slot < oldKeys.length; slot++) {
            if (oldKeys[slot] != null) {
                putInternal(oldKeys[slot], oldHashes[slot]);
                int target = slotIndexOf(oldKeys[slot]);
                if (target >= 0) {
                    matched[target] = oldMatched[slot];
                }
            }
        }
    }

    /** 遍历回调。 */
    interface KeyVisitor {
        void visit(String key, String rowHash, boolean matched);
    }
}
