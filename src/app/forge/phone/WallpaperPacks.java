package app.forge.phone;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** File-level checkpoints shared by individual and bulk wallpaper downloads. */
final class WallpaperPacks {
  private static final int[] RETRY_SECONDS = {2, 4, 8, 16};

  interface Validator {
    boolean matches(File file, Picture picture);
  }

  interface Transfer {
    void fetch(Picture picture, File part, Job job) throws IOException;
  }

  static final class Picture {
    final File file;
    final String url;
    final long bytes;
    final int width;
    final int height;
    final String sha256;
    private long verifiedTime = -1;

    Picture(File file, String url, long bytes, int width, int height, String sha256) {
      this.file = file;
      this.url = url;
      this.bytes = bytes;
      this.width = width;
      this.height = height;
      this.sha256 = sha256;
    }

    synchronized boolean installed(Validator validator) {
      if (!file.isFile() || file.length() != bytes) {
        verifiedTime = -1;
        return false;
      }
      long modified = file.lastModified();
      if (modified > 0 && modified == verifiedTime) return true;
      if (!validator.matches(file, this)) return false;
      verifiedTime = modified;
      return true;
    }
  }

  static final class Pack {
    final File directory;
    final List<Picture> pictures = new ArrayList<>();
    long bytes;

    Pack(File directory) {
      this.directory = directory;
    }

    void add(Picture picture) {
      pictures.add(picture);
      bytes += picture.bytes;
    }

    /** Count expected names only. A stray file must not conceal a missing picture. */
    List<Picture> missing(Validator validator) {
      List<Picture> missing = new ArrayList<>();
      for (Picture picture : pictures) {
        if (!picture.installed(validator)) missing.add(picture);
      }
      return missing;
    }
  }

  /** Only ask for a 304 while the last complete repository import is still intact. */
  static String repositoryStamp(File directory) {
    File[] files = directory.listFiles(file -> file.isFile() && !file.getName().startsWith("."));
    if (files == null || files.length == 0) return "";
    Arrays.sort(files);
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      for (File file : files) {
        String row = file.getName() + "\0" + file.length() + "\0" + file.lastModified() + "\0";
        sha.update(row.getBytes(StandardCharsets.UTF_8));
      }
      return Base64.getEncoder().encodeToString(sha.digest());
    } catch (NoSuchAlgorithmException e) {
      return ""; // Without a local snapshot, use a normal request.
    }
  }

  static String repositoryTag(File directory, String saved) {
    if (saved.isEmpty()) return "";
    String stamp = repositoryStamp(directory);
    return !stamp.isEmpty() && saved.startsWith(stamp + " ") ? saved.substring(stamp.length() + 1) : "";
  }

  static long size(List<Picture> pictures) {
    long bytes = 0;
    for (Picture picture : pictures) bytes += picture.bytes;
    return bytes;
  }

  static class Job {
    volatile String state = "waiting";
    volatile long done;
    volatile long total;
    volatile int saved;
    volatile String problem = "";
    volatile long startedAt;
    volatile long lastProgressAt;
    volatile HttpURLConnection activeConn;
    private volatile HttpURLConnection interrupted;
    final AtomicBoolean stop = new AtomicBoolean(false);
    final AtomicBoolean timedOut = new AtomicBoolean(false);

    void touch() {
      lastProgressAt = System.currentTimeMillis();
    }

    boolean isActive() {
      return "waiting".equals(state) || "downloading".equals(state)
          || "retrying".equals(state) || "unpacking".equals(state);
    }

    synchronized void cancel() {
      stop.set(true);
      notifyAll();
    }

    /** Break only the socket that lost its route. A later retry may already be running. */
    synchronized void interruptTransfer() {
      HttpURLConnection connection = activeConn;
      if (connection == null || connection == interrupted || stop.get()) return;
      interrupted = connection;
      problem = "Connection lost. Retrying…";
      state = "retrying";
      new Thread(() -> disconnect(connection), "forge-pack-reconnect").start();
    }

    void abortConn() {
      disconnect(activeConn);
    }

    private static void disconnect(HttpURLConnection connection) {
      if (connection != null) {
        try {
          connection.disconnect();
        } catch (RuntimeException ignored) {
          // Some Android transports already closed the socket on a network change.
        }
      }
    }

    void check() throws IOException {
      if (stop.get()) throw new IOException("stopped");
    }

    synchronized void pause(int seconds) throws IOException {
      check();
      touch();
      state = "retrying";
      long until = System.nanoTime() + seconds * 1_000_000_000L;
      while (System.nanoTime() < until) {
        check();
        try {
          wait(Math.max(1L, (until - System.nanoTime()) / 1_000_000L));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted", interrupted);
        }
      }
      check();
    }
  }

  static final class HttpStatusException extends IOException {
    final int code;

    HttpStatusException(int code) {
      super("HTTP " + code);
      this.code = code;
    }
  }

  static final class StorageException extends IOException {}

  static final class PictureException extends IOException {}

  static boolean transientFailure(IOException error) {
    if (error instanceof HttpStatusException) {
      int code = ((HttpStatusException) error).code;
      return code == -1 || code == 408 || code == 429 || (code >= 500 && code < 600);
    }
    return !(error instanceof StorageException || error instanceof PictureException
        || error instanceof javax.net.ssl.SSLHandshakeException);
  }

  /** Re-open only the interrupted file. Published files stay visible throughout. */
  static void download(Pack pack, Job job, long reserve, Validator validator, Transfer transfer)
      throws IOException {
    job.check();
    if (!pack.directory.isDirectory() && !pack.directory.mkdirs()) throw new StorageException();
    List<Picture> missing = pack.missing(validator);
    job.total = pack.bytes;
    job.done = pack.bytes - size(missing);
    job.saved = pack.pictures.size() - missing.size();
    for (Picture picture : missing) {
      long checkpoint = job.done;
      for (int attempt = 0; ; attempt++) {
        job.check();
        job.problem = "";
        job.state = "downloading";
        job.touch();
        if (pack.directory.getUsableSpace() < reserve + picture.bytes) throw new StorageException();
        File part = File.createTempFile(".download-", ".part", pack.directory);
        try {
          transfer.fetch(picture, part, job);
          if (part.length() != picture.bytes) throw new IOException("incomplete transfer");
          if (!validator.matches(part, picture)) throw new PictureException();
          synchronized (job) {
            job.check();
            if (!part.renameTo(picture.file)) throw new StorageException();
            job.done = checkpoint + picture.bytes;
            job.saved++;
          }
          break;
        } catch (IOException error) {
          job.done = checkpoint;
          job.check();
          if (pack.directory.getUsableSpace() < reserve) throw new StorageException();
          if (attempt >= RETRY_SECONDS.length || !transientFailure(error)) throw error;
          part.delete();
          int delay = RETRY_SECONDS[attempt];
          job.problem = (error instanceof HttpStatusException ? "Server busy." : "Connection lost.")
              + " Retrying…";
          job.pause(delay);
        } finally {
          part.delete();
        }
      }
    }
  }

  static void fetch(Picture picture, File part, Job job) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(picture.url).openConnection();
    connection.setConnectTimeout(8_000);
    connection.setReadTimeout(12_000);
    connection.setInstanceFollowRedirects(false);
    connection.setRequestProperty("Accept-Encoding", "identity");
    job.activeConn = connection;
    try {
      job.check();
      int code = connection.getResponseCode();
      if (code != 200) throw new HttpStatusException(code);
      long length = connection.getContentLengthLong();
      if (length >= 0 && length != picture.bytes) throw new PictureException();
      try (InputStream in = connection.getInputStream();
           FileOutputStream out = new FileOutputStream(part)) {
        byte[] buffer = new byte[32768];
        long received = 0;
        int count;
        while ((count = in.read(buffer)) > 0) {
          job.check();
          received += count;
          if (received > picture.bytes) throw new PictureException();
          out.write(buffer, 0, count);
          job.done += count;
          job.touch();
        }
      }
    } catch (RuntimeException error) {
      // Android can report a disconnected HTTP stream as an illegal state.
      if (job.interrupted != connection) throw error;
      throw new IOException("connection lost", error);
    } finally {
      synchronized (job) {
        job.activeConn = null;
        if (job.interrupted != connection) Job.disconnect(connection);
        job.interrupted = null;
      }
    }
  }
}
