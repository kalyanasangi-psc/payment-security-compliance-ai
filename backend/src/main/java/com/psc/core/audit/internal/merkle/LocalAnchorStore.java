package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Local write-once anchor directory for development and tests (ADR-0017 amendment 1). A new anchor
 * is written to a temporary file, flushed to disk, then hard-linked to its key, which fails if the
 * key exists, so a key never holds a partial file and is never replaced; the file is made
 * read-only. Symbolic links are refused. Not a substitute for Object Lock: an operator with
 * file-system access can delete files, which the verifier reports.
 */
public final class LocalAnchorStore implements AnchorStore {

  public static final String UUID_RE =
      "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

  /** Batch anchors (epoch 0, or {@code e0001}..{@code e9999}). */
  public static final String CHAIN_KEY_RE =
      "^chains/(platform|tenant:" + UUID_RE + ")/(?:e(?!0000)(\\d{4})/)?(\\d{12})\\.json$";

  /** Restore-procedure objects (ADR-0017 amendment 2 points 8 and 10). */
  static final String RESTORE_KEY_RE =
      "^restores/"
          + UUID_RE
          + "/(?:body\\.json|verification\\.json|steps/\\d{1,3}\\.json"
          + "|approvals/[a-z0-9-]{1,64}/[0-9a-f]{64}\\.sig)$";

  private static final Pattern KEY = Pattern.compile(CHAIN_KEY_RE + "|" + RESTORE_KEY_RE);

  private final Path root;
  private final Path staging;

  public LocalAnchorStore(Path root) throws IOException {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("anchor directory does not exist: " + root);
    }
    this.root = root.toRealPath();
    this.staging = this.root.resolve(".staging");
    Files.createDirectories(staging);
    requireNoLinks(staging);
  }

  @Override
  public Put putIfAbsent(String key, byte[] content) throws IOException {
    Path file = resolve(key);
    Files.createDirectories(file.getParent());
    requireNoLinks(file.getParent());
    Path tmp = staging.resolve(UUID.randomUUID() + ".tmp");
    try {
      try (FileChannel channel =
          FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        channel.write(java.nio.ByteBuffer.wrap(content));
        channel.force(true);
      }
      try {
        Files.createLink(file, tmp);
      } catch (FileAlreadyExistsException e) {
        // A link or other non-file at the key is never trusted (re-review N6).
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
          return Put.EXISTS_DIFFERENT;
        }
        return Arrays.equals(Files.readAllBytes(file), content)
            ? Put.EXISTS_SAME
            : Put.EXISTS_DIFFERENT;
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
    if (!file.toFile().setWritable(false, false)) {
      throw new IOException("could not make the anchor read-only: " + key);
    }
    syncDirectory(file.getParent());
    return Put.CREATED;
  }

  /** Any entry at the key counts, a link or directory included (review A1 L1): fail closed. */
  @Override
  public boolean exists(String key) throws IOException {
    Path file = resolve(key);
    return Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file);
  }

  @Override
  public Optional<byte[]> get(String key) throws IOException {
    Path file = resolve(key);
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      return Optional.empty();
    }
    requireNoLinks(file.getParent());
    return Optional.of(Files.readAllBytes(file));
  }

  @Override
  public List<String> keys() throws IOException {
    List<String> keys = new ArrayList<>();
    walk(root.resolve("chains"), keys);
    walk(root.resolve("restores"), keys);
    keys.sort(null);
    return keys;
  }

  private void walk(Path dir, List<String> keys) throws IOException {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      if (Files.isSymbolicLink(dir)) {
        keys.add(root.relativize(dir).toString().replace('\\', '/') + "#link");
      }
      return;
    }
    try (Stream<Path> files = Files.walk(dir)) {
      for (Path p : (Iterable<Path>) files::iterator) {
        if (Files.isSymbolicLink(p)) {
          // Reported as an unexpected key: links are never written by the store.
          keys.add(root.relativize(p).toString().replace('\\', '/') + "#link");
        } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          keys.add(root.relativize(p).toString().replace('\\', '/'));
        }
      }
    }
  }

  private Path resolve(String key) throws IOException {
    if (!KEY.matcher(key).matches()) {
      throw new IOException("invalid anchor key");
    }
    Path file = root.resolve(key).normalize();
    if (!file.startsWith(root)) {
      throw new IOException("invalid anchor key");
    }
    return file;
  }

  /** Every directory from the root down to {@code dir} is a real directory, not a link. */
  private void requireNoLinks(Path dir) throws IOException {
    for (Path p = dir; p != null && !p.equals(root); p = p.getParent()) {
      if (Files.isSymbolicLink(p)) {
        throw new IOException("anchor directories must not be symbolic links");
      }
    }
    if (!dir.toRealPath().startsWith(root)) {
      throw new IOException("anchor directory escapes the root");
    }
  }

  private static void syncDirectory(Path dir) {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      // Not supported on every platform (directory fsync); the anchor file itself is flushed.
    }
  }
}
