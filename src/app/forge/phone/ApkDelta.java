package app.forge.phone;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.util.Base64;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/** The wire format and transfer rules shared by the phone and the JVM checks. */
final class ApkDelta {
  private ApkDelta() {}

  interface Source {
    HttpURLConnection open() throws IOException;
  }

  interface Progress {
    void at(long done, long total);
  }

  /** A permanent failure of this file, as distinct from an interrupted transfer. */
  static class Invalid extends IOException {
    Invalid(String message) {
      super(message);
    }
  }

  static final class Missing extends Invalid {
    Missing() {
      super("Missing file");
    }
  }

  static boolean trusted(byte[] installedCert, String text, String signature) {
    if (text.length() > 16384 || signature.length() > 1024) return false;
    try {
      Signature verifier = Signature.getInstance("SHA256withRSA");
      verifier.initVerify(CertificateFactory.getInstance("X.509")
          .generateCertificate(new ByteArrayInputStream(installedCert)).getPublicKey());
      verifier.update("Forge Android update v1\n".getBytes(StandardCharsets.UTF_8));
      verifier.update(text.getBytes(StandardCharsets.UTF_8));
      return verifier.verify(Base64.getDecoder().decode(signature));
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      return false;
    }
  }

  static MessageDigest sha() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte value : bytes) out.append(String.format(Locale.ROOT, "%02x", value));
    return out.toString();
  }

  static String hash(File file) throws IOException {
    MessageDigest digest = sha();
    byte[] buf = new byte[65536];
    try (InputStream in = new FileInputStream(file)) {
      for (int count; (count = in.read(buf)) > 0;) digest.update(buf, 0, count);
    }
    return hex(digest.digest());
  }

  /** A completed part is reusable even if the process died before handing it over. */
  static void download(File part, long size, String digest, Source source, Progress progress)
      throws IOException {
    long start = part.length();
    if (start > size) {
      part.delete();
      throw new Invalid("Wrong partial file size");
    }
    if (start < size) {
      HttpURLConnection request = source.open();
      try {
        request.setRequestProperty("Accept-Encoding", "identity");
        if (start > 0) request.setRequestProperty("Range", "bytes=" + start + "-");
        int status = request.getResponseCode();
        if (status == 206) {
          String expected = "bytes " + start + "-" + (size - 1) + "/" + size;
          if (!expected.equals(request.getHeaderField("Content-Range"))) {
            throw new Invalid("Unexpected range");
          }
        } else if (status == 200) {
          start = 0; // A server without range support sent a complete response.
        } else if (status == 404 || status == 410) {
          throw new Missing();
        } else if (status == 416) {
          throw new Invalid("Unavailable file");
        } else {
          throw new IOException("Download unavailable");
        }
        long length = request.getContentLengthLong();
        if (length >= 0 && length != size - start) throw new Invalid("Wrong length");
        if (request.getContentEncoding() != null && !"identity".equals(request.getContentEncoding())) {
          throw new Invalid("Unexpected encoding");
        }
        try (InputStream in = request.getInputStream();
             OutputStream out = new FileOutputStream(part, start > 0)) {
          long done = start, told = start;
          byte[] buf = new byte[65536];
          progress.at(start, size);
          for (int count; (count = in.read(buf)) > 0;) {
            done += count;
            if (done > size) throw new Invalid("Too many bytes");
            out.write(buf, 0, count);
            if (done == size || done - told >= size / 50) {
              progress.at(done, size);
              told = done;
            }
          }
        }
      } finally {
        request.disconnect();
      }
    }
    if (part.length() < size) throw new EOFException();
    if (part.length() != size || !digest.equals(hash(part))) {
      part.delete();
      throw new Invalid("Wrong file digest");
    }
  }

  /** Never inflate an APK entry or re-sign anything. Copy its exact on-disk bytes. */
  static void apply(File base, File patch, File output, long size) throws IOException {
    try (RandomAccessFile old = new RandomAccessFile(base, "r");
         DataInputStream in = new DataInputStream(new BufferedInputStream(
             new GZIPInputStream(new FileInputStream(patch), 65536)));
         OutputStream out = new BufferedOutputStream(new FileOutputStream(output))) {
      if (in.readInt() != 0x46445031) throw new Invalid("Unknown update format");
      byte[] buf = new byte[65536];
      long remaining = size, limit = old.length();
      int records = 0;
      while (remaining > 0) {
        int offset = in.readInt(), length = in.readInt();
        if (++records > 131072 || length <= 0 || length > remaining || offset < -1
            || (offset >= 0 && offset > limit - length)) {
          throw new Invalid("Invalid copy range");
        }
        remaining -= length;
        if (offset >= 0) old.seek(offset);
        while (length > 0) {
          int count = Math.min(length, buf.length);
          if (offset < 0) in.readFully(buf, 0, count);
          else old.readFully(buf, 0, count);
          out.write(buf, 0, count);
          length -= count;
        }
      }
      if (in.read() != -1) throw new Invalid("Unexpected patch data");
    } catch (ZipException | EOFException e) {
      throw new Invalid("Damaged patch");
    }
  }
}
