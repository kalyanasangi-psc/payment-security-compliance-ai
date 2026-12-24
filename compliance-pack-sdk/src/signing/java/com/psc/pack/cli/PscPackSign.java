package com.psc.pack.cli;

import com.psc.pack.bundle.Bundle;
import com.psc.pack.bundle.PackSignature;
import com.psc.pack.bundle.PackSignatures;
import com.psc.pack.crypto.P256;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;

/**
 * Development stand-in for the pack-signing service (ADR-0033 §3). NOT for production: the KMS
 * signer replaces it in increment 1.7. Keys are written outside the repository and never committed.
 *
 * <pre>
 *   psc-pack-sign keygen &lt;keyDir&gt; &lt;keyId&gt;
 *   psc-pack-sign sign &lt;bundle&gt; &lt;keyDir&gt; &lt;keyId&gt;
 * </pre>
 */
public final class PscPackSign {

  private PscPackSign() {}

  public static void main(String[] args) {
    System.exit(run(args, System.out));
  }

  public static int run(String[] args, PrintStream out) {
    try {
      if (args.length == 3 && "keygen".equals(args[0])) {
        return keygen(Path.of(args[1]), args[2], out);
      }
      if (args.length == 4 && "sign".equals(args[0])) {
        return sign(Path.of(args[1]), Path.of(args[2]), args[3], out);
      }
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      out.println("{\"tool\":\"psc-pack-sign\",\"status\":\"error\"}");
      return PscPack.ENVIRONMENT;
    }
    out.println(
        "{\"tool\":\"psc-pack-sign\",\"status\":\"error\",\"usage\":\"keygen <keyDir> <keyId> | sign <bundle> <keyDir> <keyId>\"}");
    return PscPack.ENVIRONMENT;
  }

  private static int keygen(Path dir, String keyId, PrintStream out) throws IOException {
    requireKeyId(keyId);
    Files.createDirectories(dir);
    KeyPair pair = P256.generate();
    Path privateKey = dir.resolve(keyId + ".private");
    // Created with owner-only permissions (no umask window) and never overwritten.
    try {
      Files.createFile(
          privateKey,
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException e) {
      Files.createFile(privateKey);
    }
    Files.writeString(privateKey, P256.encodePrivate(pair.getPrivate()), StandardCharsets.US_ASCII);
    String publicKey = P256.encodePublic(pair.getPublic());
    Files.writeString(
        dir.resolve(keyId + ".public"),
        publicKey,
        StandardCharsets.US_ASCII,
        java.nio.file.StandardOpenOption.CREATE_NEW,
        java.nio.file.StandardOpenOption.WRITE);
    out.println(
        "{\"tool\":\"psc-pack-sign\",\"status\":\"pass\",\"keyId\":\""
            + keyId
            + "\",\"publicKey\":\""
            + publicKey
            + "\"}");
    return PscPack.PASS;
  }

  private static void requireKeyId(String keyId) {
    if (!keyId.matches("^[a-z0-9][a-z0-9-]{0,63}$")) {
      throw new IllegalArgumentException("invalid key id");
    }
  }

  private static int sign(Path bundle, Path dir, String keyId, PrintStream out)
      throws IOException, GeneralSecurityException {
    requireKeyId(keyId);
    byte[] bytes = Files.readAllBytes(bundle);
    Bundle.read(bytes);
    String digest = Bundle.sha256Hex(bytes);
    var key =
        P256.decodePrivate(
            Files.readString(dir.resolve(keyId + ".private"), StandardCharsets.US_ASCII));
    PackSignature signature = PackSignatures.signer(keyId, key).sign(digest);
    Path sig = Path.of(bundle + ".sig");
    Files.writeString(sig, signature.toJson() + "\n", StandardCharsets.UTF_8);
    out.println(
        "{\"tool\":\"psc-pack-sign\",\"status\":\"pass\",\"signature\":\""
            + sig
            + "\",\"sha256\":\""
            + digest
            + "\"}");
    return PscPack.PASS;
  }
}
