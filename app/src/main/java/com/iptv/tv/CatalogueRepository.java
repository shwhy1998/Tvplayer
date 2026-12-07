package com.iptv.tv;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

final class CatalogueRepository {
    interface Listener {
        void onCatalogue(Playlist catalogue);
        void onComplete(String result, boolean failed);
    }

    private final CatalogueCache cache;
    private final ExecutorService worker = Executors.newCachedThreadPool();
    private final AtomicBoolean cacheClearPending = new AtomicBoolean();
    private Future<?> active;
    private volatile long generation;

    CatalogueRepository(CatalogueCache cache) {
        this.cache = cache;
    }

    static boolean refreshDue(int hours, long previous, boolean failed, long now) {
        long delay = failed ? 60_000L : hours * 3_600_000L;
        return hours > 0 && (previous == 0 || now - previous >= delay);
    }

    synchronized void refresh(String source, Playlist current, boolean fetchList, boolean fetchGuide,
                 boolean readCache, Listener listener) {
        cancel();
        long request = generation;
        active = worker.submit(() -> {
            Playlist latest = readCache ? readCache(request, source) : current;
            if (Thread.currentThread().isInterrupted()) return;
            if (readCache && latest != null) listener.onCatalogue(latest);
            boolean changed = false;
            boolean updateGuide = fetchGuide;
            boolean listFailed = false;
            if (fetchList || latest == null) {
                try {
                    Playlist fresh = Playlist.load(source);
                    if (Thread.currentThread().isInterrupted()) return;
                    boolean guideChanged = latest == null || !Objects.equals(latest.guideUrl, fresh.guideUrl);
                    if (!guideChanged) fresh.guide.putAll(latest.guide);
                    latest = fresh;
                    changed = true;
                    updateGuide |= guideChanged;
                    listener.onCatalogue(latest);
                } catch (IOException failure) {
                    if (Thread.currentThread().isInterrupted()) return;
                    listFailed = true;
                    android.util.Log.w("IptvCatalogue", "Playlist refresh failed", failure);
                }
            }
            boolean hasGuide = latest != null && latest.guideUrl != null;
            boolean guideFailed = false;
            if (latest != null) {
                if (updateGuide && hasGuide) guideFailed = !publishGuide(request, source, latest, listener);
                else if (changed) writeCache(request, source, latest);
            }
            if (!Thread.currentThread().isInterrupted()) {
                listener.onComplete(result(listFailed, hasGuide, guideFailed), listFailed || guideFailed);
            }
        });
    }

    private boolean publishGuide(long request, String source, Playlist base, Listener listener) {
        try {
            Playlist updated = new Playlist();
            updated.channels.addAll(base.channels);
            updated.guideUrl = base.guideUrl;
            updated.guide.putAll(base.loadGuide());
            if (!writeCache(request, source, updated)) return false;
            listener.onCatalogue(updated);
            return true;
        } catch (Exception failure) {
            if (Thread.currentThread().isInterrupted()) return false;
            android.util.Log.w("IptvCatalogue", "EPG refresh failed", failure);
            writeCache(request, source, base);
            return false;
        }
    }

    private String result(boolean listFailed, boolean hasGuide, boolean guideFailed) {
        if (listFailed) return "刷新失败：无法读取直播源";
        if (guideFailed) return "直播源已刷新，EPG 刷新失败";
        return hasGuide ? "刷新完成：直播源和 EPG 已更新" : "直播源刷新完成，未配置 EPG";
    }

    private Playlist readCache(long request, String source) {
        synchronized (cache) {
            clearPendingCache();
            return request == generation ? cache.read(source) : null;
        }
    }

    private boolean writeCache(long request, String source, Playlist playlist) {
        synchronized (cache) {
            clearPendingCache();
            if (request != generation) return false;
            cache.write(source, playlist);
            return true;
        }
    }

    private void clearPendingCache() {
        if (cacheClearPending.getAndSet(false)) cache.clear();
    }

    private void cancel() {
        generation++;
        if (active != null) active.cancel(true);
    }

    synchronized void clearCache() {
        cancel();
        cacheClearPending.set(true);
        worker.execute(() -> {
            synchronized (cache) {
                clearPendingCache();
            }
        });
    }

    synchronized void close() {
        cancel();
        worker.shutdownNow();
    }
}
