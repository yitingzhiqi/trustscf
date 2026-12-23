package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Test double of Milvus or Elasticsearch: chunk id to chunk and vector; can be switched off. */
final class InMemoryChunkStore implements ChunkStore {

    record Entry(Chunk chunk, float[] vector) {
    }

    private final String name;
    private final Map<String, Entry> entries = new TreeMap<>();
    private boolean down;
    int upserts;
    int readied;

    InMemoryChunkStore(String name) {
        this.name = name;
    }

    void setDown(boolean down) {
        this.down = down;
    }

    Map<String, Entry> entries() {
        return entries;
    }

    List<String> ids() {
        return List.copyOf(entries.keySet());
    }

    void put(Chunk chunk) {
        entries.put(chunk.chunkId(), new Entry(chunk, new float[0]));
    }

    private void check() {
        if (down) {
            throw new IndexUnavailableException(name.toUpperCase() + "_UNAVAILABLE", name + " down", null);
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void ensureReady() {
        check();
        readied++;
    }

    @Override
    public void upsert(ChunkBatch batch) {
        check();
        upserts++;
        for (int i = 0; i < batch.chunks().size(); i++) {
            Chunk c = batch.chunks().get(i);
            entries.put(c.chunkId(), new Entry(c, batch.vectors().get(i)));
        }
    }

    @Override
    public void drop() {
        check();
        entries.clear();
    }

    @Override
    public void deleteFromSeq(String docId, int version, int fromSeq) {
        check();
        entries.values().removeIf(e -> e.chunk().docId().equals(docId) && e.chunk().version() == version
                && e.chunk().seq() >= fromSeq);
    }

    @Override
    public void deleteOlderThan(String docId, int version) {
        check();
        entries.values().removeIf(e -> e.chunk().docId().equals(docId) && e.chunk().version() < version);
    }

    @Override
    public void deleteVersion(String docId, int version) {
        check();
        entries.values().removeIf(e -> e.chunk().docId().equals(docId) && e.chunk().version() == version);
    }
}
