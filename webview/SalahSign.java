// Salah OS WebView signer: sign <keystore> <passwordFile | env:VAR> <alias> <in.apk> <out.apk> | verify <apk>
// Uses Google's apksig (the code inside apksigner). v2+v3 only (minSdk 29), .so entries page-aligned to 4096.
import com.android.apksig.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;

public class SalahSign {
  static String sha256(byte[] b) throws Exception {
    byte[] d = MessageDigest.getInstance("SHA-256").digest(b); StringBuilder s = new StringBuilder();
    for (int i = 0; i < d.length; i++) s.append(i > 0 ? ":" : "").append(String.format("%02X", d[i])); return s.toString(); }
  static void verify(File apk) throws Exception {
    ApkVerifier.Result r = new ApkVerifier.Builder(apk).build().verify();
    System.out.println("verified=" + r.isVerified() + " v1=" + r.isVerifiedUsingV1Scheme() + " v2=" + r.isVerifiedUsingV2Scheme()
      + " v3=" + r.isVerifiedUsingV3Scheme() + " v3.1=" + r.isVerifiedUsingV31Scheme());
    for (X509Certificate c : r.getSignerCertificates()) System.out.println("signer: " + c.getSubjectX500Principal() + "  cert SHA-256: " + sha256(c.getEncoded()));
    r.getErrors().forEach(e -> System.out.println("ERROR " + e)); r.getWarnings().forEach(w -> System.out.println("WARN " + w));
    if (!r.isVerified()) System.exit(2);
  }
  public static void main(String[] a) throws Exception {
    if (a[0].equals("verify")) { verify(new File(a[1])); return; }
    // a[2]: "env:NAME" reads the password from that environment variable, otherwise it is a password file.
    String src = a[2].startsWith("env:") ? System.getenv(a[2].substring(4)) : new String(Files.readAllBytes(Paths.get(a[2])));
    if (src == null || src.trim().isEmpty()) { System.err.println("no keystore password in " + a[2]); System.exit(3); }
    char[] pw = src.trim().toCharArray();
    KeyStore ks = KeyStore.getInstance("PKCS12"); try (InputStream in = new FileInputStream(a[1])) { ks.load(in, pw); }
    PrivateKey key = (PrivateKey) ks.getKey(a[3], pw);
    X509Certificate cert = (X509Certificate) ks.getCertificate(a[3]);
    ApkSigner.SignerConfig sc = new ApkSigner.SignerConfig.Builder("SALAHOS", key, List.of(cert)).build();
    new ApkSigner.Builder(List.of(sc)).setInputApk(new File(a[4])).setOutputApk(new File(a[5]))
      .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).setV4SigningEnabled(false)
      .setAlignmentPreserved(false).setLibraryPageAlignmentBytes(4096).setCreatedBy("Salah OS").build().sign();
    Arrays.fill(pw, '\0');
    verify(new File(a[5]));
  }
}
