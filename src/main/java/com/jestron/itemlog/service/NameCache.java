package com.jestron.itemlog.service;

import java.util.Collection;
import java.util.NavigableSet;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * Tab tamamlama için loglarda geçen oyuncu adları.
 * Açılışta bir kez veritabanından dolar, sonra yeni loglarla kendiliğinden güncellenir.
 * Sıralı küme olduğu için arama tüm isimleri değil sadece eşleşenleri gezer.
 */
public final class NameCache {

    public static final int LIMIT = 20_000;

    private final NavigableSet<String> names = new ConcurrentSkipListSet<>(String.CASE_INSENSITIVE_ORDER);

    public void add(String name) {
        if (name != null && !name.isEmpty()) names.add(name);
    }

    public void collect(Collection<String> out, String prefix, int max) {
        for (String n : names.tailSet(prefix, true)) {
            if (out.size() >= max || !n.regionMatches(true, 0, prefix, 0, prefix.length())) return;
            out.add(n);
        }
    }
}
