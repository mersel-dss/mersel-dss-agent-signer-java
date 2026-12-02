/*
 * Copyright 2026 Mersel DSS
 * SPDX-License-Identifier: Apache-2.0 WITH LicenseRef-Mersel-Brand-Attribution
 *
 * Bu dosya, "Mersel Marka Atıf Eki" ile genişletilmiş Apache Lisansı
 * sürüm 2.0 ("Lisans") altında lisanslanmıştır. Bu dosyayı yalnızca
 * Lisans ve Ek şartlarına uygun olarak kullanabilirsiniz. Lisans ve
 * Ek'in tam metni proje kök dizinindeki LICENSE dosyasındadır; temel
 * Apache Lisansı metnine
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * adresinden de ulaşabilirsiniz.
 *
 * Yürürlükteki hukuk aksini gerektirmedikçe veya yazılı olarak
 * anlaşılmadıkça, Lisans kapsamında dağıtılan yazılım "OLDUĞU GİBİ"
 * esasıyla, açık ya da örtük HİÇBİR GARANTİ veya KOŞUL OLMAKSIZIN
 * sunulur. Lisans kapsamındaki haklar ve sınırlamalar için Lisans
 * metnine bakınız.
 *
 * Mersel Marka Atıf Eki, uygulamanın kullanıcı arayüzünde render
 * edilen marka atıflarının (splash penceresindeki "MERSEL DSS" marka
 * işareti, ana pencerenin üst kısmındaki Mersel banner / logo ve
 * altbilgi satırındaki mersel.io credit'i) her dağıtımda korunmasını
 * zorunlu kılar. Detay için LICENSE 2. Madde ve TRADEMARK.md.
 */
package io.mersel.dss.agent.api.services.keystore;

import java.math.BigInteger;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.Security;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import io.mersel.dss.agent.api.exceptions.CertificateLookupException;
import io.mersel.dss.agent.api.exceptions.Pkcs11AuthException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;

/**
 * <b>Yazılım</b> keystore (PKCS#12 / PFX sanal kart ve testler) için imzalama oturumu
 * sarmalayıcısı.
 *
 * <p>Akıllı kart (PKCS#11) akışları bu sınıfı <b>kullanmaz</b>; tüm kart işlemleri {@link
 * IaikPkcs11Signer} üzerinden doğrudan PKCS#11 ile yapılır (JDK SunPKCS11 provider'ı agent'ta
 * kullanılmaz). Sınıf adı tarihsel; API PAdES / counter-signature gövdelerinin yazılım anahtarıyla
 * da aynı kodu paylaşabilmesi için korunmuştur.
 *
 * <pre>
 *     try (Pkcs11Session s = Pkcs11Session.forPkcs12(keyStore, password)) {
 *         String alias = s.resolveAlias(certificateIdOrSerial);
 *         PrivateKey key = s.getPrivateKey(alias);
 *         Certificate[] chain = s.getCertificateChain(alias);
 *         // ... iText / XAdES imzalama ...
 *     } // close → parola char[] sıfırlanır
 * </pre>
 *
 * <p>Test edilebilirlik için {@link #wrapForTest(KeyStore, Provider, String)} fabrikası mevcuttur.
 */
public final class Pkcs11Session implements AutoCloseable {

  private static final AtomicInteger SEQ = new AtomicInteger(0);

  private final Provider provider;
  private final KeyStore keyStore;
  private final String providerName;
  private final char[] pin;

  private Pkcs11Session(Provider provider, KeyStore keyStore, String providerName, char[] pin) {
    this.provider = provider;
    this.keyStore = keyStore;
    this.providerName = providerName;
    this.pin = pin;
  }

  /**
   * Test akışları için: yüklü bir software KeyStore'u (örn. PKCS12 in-memory) Pkcs11Session arayüzü
   * üzerinden kullanılabilir kılar. Provider olarak sertifika oluşturma sırasında kullanılan
   * provider (örn. {@code SunRsaSign} veya {@code BC}) verilebilir.
   *
   * <p>{@link #close()} provider'ı kaldırmaz; provider'ın sahipliği test ortamına aittir.
   */
  public static Pkcs11Session wrapForTest(KeyStore keyStore, Provider provider, String pin) {
    if (keyStore == null) throw new IllegalArgumentException("keyStore null olamaz.");
    if (provider == null) throw new IllegalArgumentException("provider null olamaz.");
    char[] pinChars = pin == null ? new char[0] : pin.toCharArray();
    String name = "merselSignerTest-" + SEQ.incrementAndGet();
    return new Pkcs11Session(provider, keyStore, name, pinChars);
  }

  /**
   * Sanal PKCS#12 (PFX) kartı için yazılım oturumu açar: BouncyCastle provider'ı garanti edilir ve
   * yüklenmiş keystore bu provider üzerinden imzalama için sarmalanır. {@link #close()} BC'yi
   * kaldırmaz (global, paylaşımlı provider).
   *
   * @param keyStore parolası önceden doğrulanmış PKCS#12 keystore
   * @param password keystore / key parolası
   */
  public static Pkcs11Session forPkcs12(KeyStore keyStore, String password) {
    if (keyStore == null) {
      throw new IllegalArgumentException("keyStore null olamaz.");
    }
    BouncyCastleSetup.ensureRegistered();
    Provider provider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    if (provider == null) {
      throw new Pkcs11LibraryException(
          "BouncyCastle provider bulunamadı; PFX imzalama için gerekli.");
    }
    char[] pinChars = password == null ? new char[0] : password.toCharArray();
    String name = "merselPfxSigner-" + SEQ.incrementAndGet();
    return new Pkcs11Session(provider, keyStore, name, pinChars);
  }

  /* ------------------------------------------------------------------ */
  /* Accessors                                                           */
  /* ------------------------------------------------------------------ */

  public Provider getProvider() {
    return provider;
  }

  public String getProviderName() {
    return providerName;
  }

  public KeyStore getKeyStore() {
    return keyStore;
  }

  /* ------------------------------------------------------------------ */
  /* Lookup helpers                                                      */
  /* ------------------------------------------------------------------ */

  public List<TokenCertificate> listCertificates() {
    List<TokenCertificate> result = new ArrayList<TokenCertificate>();
    try {
      Enumeration<String> aliases = keyStore.aliases();
      while (aliases.hasMoreElements()) {
        String alias = aliases.nextElement();
        Certificate cert = keyStore.getCertificate(alias);
        if (cert instanceof X509Certificate) {
          result.add(new TokenCertificate(alias, (X509Certificate) cert));
        }
      }
    } catch (KeyStoreException e) {
      throw new CertificateLookupException(
          "Karttaki alias'lar listelenemedi: " + e.getMessage(), e);
    }
    return result;
  }

  /**
   * {@code identifier} olarak kabul edilenler (sırayla denenir):
   *
   * <ol>
   *   <li>KeyStore alias adı
   *   <li>X.509 serial number (büyük harf hex; baştaki 0'lar normalleştirilir)
   *   <li>SHA-1 thumbprint (hex)
   * </ol>
   *
   * @throws CertificateLookupException eşleşen sertifika yoksa
   */
  public String resolveAlias(String identifier) {
    if (identifier == null || identifier.trim().isEmpty()) {
      throw new IllegalArgumentException("identifier boş olamaz.");
    }
    String trimmed = identifier.trim();

    try {
      if (keyStore.containsAlias(trimmed)) {
        return trimmed;
      }
    } catch (KeyStoreException e) {
      throw new CertificateLookupException("KeyStore.containsAlias hatası: " + e.getMessage(), e);
    }

    String normalisedHex =
        trimmed.replaceAll("\\s+", "").replaceFirst("^0x", "").toUpperCase(Locale.ROOT);
    BigInteger asBigInt;
    try {
      asBigInt = new BigInteger(normalisedHex, 16);
    } catch (NumberFormatException nfe) {
      asBigInt = null;
    }

    for (TokenCertificate tc : listCertificates()) {
      X509Certificate cert = tc.getCertificate();

      String certSerialHex = cert.getSerialNumber().toString(16).toUpperCase(Locale.ROOT);
      if (asBigInt != null && cert.getSerialNumber().equals(asBigInt)) {
        return tc.getAlias();
      }
      if (normalisedHex.equalsIgnoreCase(certSerialHex)) {
        return tc.getAlias();
      }

      String thumb = sha1Thumbprint(cert);
      if (thumb != null && thumb.equalsIgnoreCase(normalisedHex)) {
        return tc.getAlias();
      }
    }
    throw new CertificateLookupException(
        "Kartta '" + identifier + "' tanımlayıcısıyla eşleşen sertifika yok.");
  }

  private static String sha1Thumbprint(X509Certificate cert) {
    try {
      java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
      byte[] hash = md.digest(cert.getEncoded());
      StringBuilder sb = new StringBuilder(hash.length * 2);
      for (byte b : hash) {
        sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
      }
      return sb.toString();
    } catch (Exception e) {
      return null;
    }
  }

  public PrivateKey getPrivateKey(String alias) {
    try {
      return (PrivateKey) keyStore.getKey(alias, pin);
    } catch (UnrecoverableKeyException e) {
      // Parola key'i açamadı; cause zincirinde PKCS#11 kodu varsa ona göre yapılandır, yoksa
      // generic auth fail.
      Pkcs11Errors.Outcome outcome = Pkcs11Errors.classify(e);
      if (outcome.getKind() == Pkcs11Errors.Kind.UNKNOWN) {
        throw new Pkcs11AuthException("Private key alınamadı: PIN doğrulaması başarısız.", e);
      }
      throw new Pkcs11AuthException(
          outcome.getErrorCode(),
          "Private key alınamadı: " + outcome.getMessage(),
          e,
          outcome.getPkcs11Code(),
          outcome.isLocked(),
          outcome.getAttemptsRemainingHint());
    } catch (KeyStoreException | java.security.NoSuchAlgorithmException e) {
      throw new CertificateLookupException("Private key alınamadı: " + e.getMessage(), e);
    }
  }

  public Certificate[] getCertificateChain(String alias) {
    Certificate[] chain;
    try {
      chain = keyStore.getCertificateChain(alias);
    } catch (KeyStoreException e) {
      throw new CertificateLookupException("Sertifika zinciri alınamadı: " + e.getMessage(), e);
    }
    if (chain == null || chain.length == 0) {
      Certificate single;
      try {
        single = keyStore.getCertificate(alias);
      } catch (KeyStoreException e) {
        throw new CertificateLookupException("Sertifika alınamadı: " + e.getMessage(), e);
      }
      if (single == null) {
        throw new CertificateLookupException("Alias için sertifika yok: " + alias);
      }
      chain = new Certificate[] {single};
    }
    return chain;
  }

  /** Parola kopyasını sıfırlar. Provider global olduğu için kaldırılmaz. */
  @Override
  public void close() {
    if (pin != null) {
      Arrays.fill(pin, '\0');
    }
  }
}
