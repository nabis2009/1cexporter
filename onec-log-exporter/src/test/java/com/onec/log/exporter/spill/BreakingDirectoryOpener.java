package com.onec.log.exporter.spill;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * Открывает каталоги по-настоящему, но выбранные листинги ломает посередине — так, как ломает
 * {@code readdir} на сбойном диске или протухшем дескрипторе NFS: итератор отдаёт первую запись и
 * бросает {@link DirectoryIteratorException}, а в пустом каталоге бросает сразу.
 *
 * <p>Какие листинги ломать, тест решает по каталогу и маске и может переключить это на ходу — например,
 * после того как писатель построен. Вместо {@code DirectoryIteratorException} листинг может бросать
 * {@code Error} ({@link #throwing}) — сбой, который в {@code IOException} не перевести.
 */
final class BreakingDirectoryOpener implements DiskSpillWriter.DirectoryOpener {

    private static final BiPredicate<Path, String> NONE = (directory, glob) -> false;

    private volatile BiPredicate<Path, String> breaks = NONE;
    private volatile Supplier<? extends Error> error;
    private final AtomicInteger broken = new AtomicInteger();

    /** Листинг ровно этого каталога с этой маской. */
    static BiPredicate<Path, String> listing(Path directory, String glob) {
        return (d, g) -> d.equals(directory) && g.equals(glob);
    }

    /** С этого момента ломает листинги, которые выбирает {@code which}. */
    BreakingDirectoryOpener breakListings(BiPredicate<Path, String> which) {
        this.breaks = which;
        return this;
    }

    /** Ломать не {@link DirectoryIteratorException}, а этим {@code Error}. */
    BreakingDirectoryOpener throwing(Supplier<? extends Error> error) {
        this.error = error;
        return this;
    }

    /** Сколько раз листинг сломался — тест убеждается, что сбой вообще случился. */
    int brokenListings() {
        return broken.get();
    }

    @Override
    public DirectoryStream<Path> open(Path directory, String glob) throws IOException {
        DirectoryStream<Path> real = Files.newDirectoryStream(directory, glob);
        if (!breaks.test(directory, glob)) {
            return real;
        }
        return new DirectoryStream<>() {
            @Override
            public Iterator<Path> iterator() {
                return new BreakingIterator(real.iterator(), directory);
            }

            @Override
            public void close() throws IOException {
                real.close();
            }
        };
    }

    /** Отдаёт первую запись и ломается на следующей. */
    private final class BreakingIterator implements Iterator<Path> {
        private final Iterator<Path> entries;
        private final Path directory;
        private boolean handedOne;

        BreakingIterator(Iterator<Path> entries, Path directory) {
            this.entries = entries;
            this.directory = directory;
        }

        @Override
        public boolean hasNext() {
            if (!handedOne && entries.hasNext()) {
                return true;
            }
            broken.incrementAndGet();
            Supplier<? extends Error> breakWith = error;
            if (breakWith != null) {
                throw breakWith.get();
            }
            throw new DirectoryIteratorException(new IOException(directory + ": Input/output error"));
        }

        @Override
        public Path next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            handedOne = true;
            return entries.next();
        }
    }
}
