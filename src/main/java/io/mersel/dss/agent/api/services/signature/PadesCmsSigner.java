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
package io.mersel.dss.agent.api.services.signature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.IssuerSerial;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.signatures.IExternalSignatureContainer;

import io.mersel.dss.agent.api.services.keystore.IaikPkcs11Signer;

/**
 * PAdES-B-B (CADES) seviyesi PDF imzası için <b>manuel CMS</b> kurucu — iText 7 {@link
 * IExternalSignatureContainer} kontratını implemente eder.
 *
 * <h2>Neden manuel?</h2>
 *
 * iText 7'nin built-in {@code PdfSigner.signDetached(... CryptoStandard.CADES)} yolu {@code
 * id-aa-signingCertificateV2} (RFC 5035) attribute'ını kurarken {@link
 * ESSCertIDv2#getIssuerSerial() issuerSerial} alanını <b>OPTIONAL kabul edip yazmıyor</b>. RFC 5035
 * §3 bunu {@code OPTIONAL} olarak tanımlar; ancak Türkiye e-imza ekosisteminde TÜBİTAK / Kamu SM
 * doğrulayıcıları (İmzAGER, MA3, Cybersoft Verifier vb.) bu alanı <b>ZORUNLU</b> sayar ve eksik
 * olduğunda "İmzacı Sertifikası Özelliği V2 Kontrolcüsü → Özellik issuer serial alanı içermiyor"
 * şeklinde fail döner.
 *
 * <p>Bu sınıf {@code SigningCertificateV2} attribute'ını eksiksiz kurar:
 *
 * <pre>
 *   ESSCertIDv2 ::= SEQUENCE {
 *       hashAlgorithm   AlgorithmIdentifier DEFAULT id-sha256,
 *       certHash        OCTET STRING,
 *       issuerSerial    IssuerSerial   ← ZORUNLU yazılır
 *   }
 *   IssuerSerial ::= SEQUENCE {
 *       issuer       GeneralNames,
 *       serialNumber CertificateSerialNumber
 *   }
 * </pre>
 *
 * <h2>İmza algoritması seçimi</h2>
 *
 * Server projesindeki {@code DigestAlgorithmResolverService} ile aynı kural: <b>sertifikanın public
 * key parametresi</b> taban alınır, CA'nın sertifikayı imzalarken kullandığı algoritma ({@code
 * cert.getSigAlgName()}) <em>kasıtlı olarak yok sayılır</em>. EC için curve büyüklüğü (NIST SP
 * 800-57), RSA için SHA-256 default.
 *
 * <ul>
 *   <li>RSA → SHA-256 + RSASSA-PKCS1-v1_5 ({@code 1.2.840.113549.1.1.11})
 *   <li>EC P-256 → SHA-256 + ECDSA ({@code 1.2.840.10045.4.3.2})
 *   <li>EC P-384 → SHA-384 + ECDSA ({@code 1.2.840.10045.4.3.3})
 *   <li>EC P-521 → SHA-512 + ECDSA ({@code 1.2.840.10045.4.3.4})
 * </ul>
 *
 * <h2>İmzalayıcı akışı</h2>
 *
 * <ul>
 *   <li><b>Akıllı kart</b> ({@link #onCard}): imza, {@link IaikPkcs11Signer#signData} ile doğrudan
 *       PKCS#11 üzerinden alınır (SunPKCS11 / JCA provider yok). Kartın döndürdüğü ECDSA {@code
 *       R||S} ham imzası CMS'in beklediği DER {@code SEQUENCE{r, s}} biçimine çevrilir.
 *   <li><b>Yazılım keystore</b> (PFX / test): {@link JcaContentSignerBuilder} + private key.
 * </ul>
 *
 * Digest calculator (signed attributes ve cert hash hesabı) her iki yolda da {@code BouncyCastle}
 * provider'ında, saf yazılımla çalışır.
 *
 * <h2>Çıktı</h2>
 *
 * iText 7 {@code PdfSigner.signExternalContainer(container, estimatedSize)} çağrısı bu sınıfın
 * {@link #sign(InputStream)}'inden gelen DER-encoded CMS SignedData byte'larını PDF imza
 * dictionary'sinin {@code /Contents} alanına gömüp byte range'i ona göre günceller. {@link
 * #modifySigningDictionary(PdfDictionary)} ETSI {@code SubFilter}'ı ({@code ETSI.CAdES.detached})
 * set eder.
 */
final class PadesCmsSigner implements IExternalSignatureContainer {

  private static final Logger log = LoggerFactory.getLogger(PadesCmsSigner.class);

  /**
   * BC digest calculator provider için sabit isim. {@link
   * io.mersel.dss.agent.api.services.keystore.BouncyCastleSetup#ensureRegistered()} BC'yi 1.
   * pozisyona kayıt etmiş olur, bu sınıf çağrıldığında provider mevcut.
   */
  private static final String BC_PROVIDER = BouncyCastleProvider.PROVIDER_NAME;

  private final X509Certificate signingCertificate;
  private final List<X509Certificate> certificateChain;
  private final ContentSignerSource contentSignerSource;

  /** Digest seçimi: cert public key'e göre çözümlenmiş. */
  private final SigAlg sigAlg;

  /** Yazılım keystore (PFX / test) yolu: imza JCA provider'ındaki private key ile atılır. */
  PadesCmsSigner(
      final PrivateKey privateKey,
      X509Certificate[] chain,
      final String signatureProviderName,
      final SigAlg sigAlg) {
    this(
        chain,
        sigAlg,
        () ->
            new JcaContentSignerBuilder(sigAlg.jcaSignatureAlgorithm)
                .setProvider(signatureProviderName)
                .build(privateKey));
    if (privateKey == null) throw new IllegalArgumentException("privateKey null olamaz");
    if (signatureProviderName == null || signatureProviderName.trim().isEmpty()) {
      throw new IllegalArgumentException("signatureProviderName null/boş olamaz");
    }
  }

  private PadesCmsSigner(X509Certificate[] chain, SigAlg sigAlg, ContentSignerSource source) {
    if (chain == null || chain.length == 0) {
      throw new IllegalArgumentException("certificate chain boş olamaz");
    }
    if (sigAlg == null) {
      throw new IllegalArgumentException("sigAlg null olamaz");
    }
    this.signingCertificate = chain[0];
    this.certificateChain = new ArrayList<>(Arrays.asList(chain));
    this.sigAlg = sigAlg;
    this.contentSignerSource = source;
  }

  /**
   * Akıllı kart yolu: imza {@code card} üzerinden (açık + login olmuş IAIK oturumu) alınır. Kart
   * oturumu {@link #sign(InputStream)} süresince açık kalmalıdır.
   */
  static PadesCmsSigner onCard(
      IaikPkcs11Signer card,
      IaikPkcs11Signer.NativeSigningKey key,
      X509Certificate[] chain,
      SigAlg sigAlg) {
    if (card == null) throw new IllegalArgumentException("card null olamaz");
    if (key == null) throw new IllegalArgumentException("key null olamaz");
    return new PadesCmsSigner(chain, sigAlg, () -> new CardContentSigner(card, key, sigAlg));
  }

  /**
   * iText'in PDF byte range stream'i üzerinden CMS SignedData (detached) üret.
   *
   * <p>Akış:
   *
   * <ol>
   *   <li>Stream'i tamamen oku — byte range, signature placeholder dışındaki tüm PDF byte'larıdır.
   *   <li>{@link SigningCertificateV2} attribute'ını <b>IssuerSerial dahil</b> kur.
   *   <li>BC {@link CMSSignedDataGenerator} ile signed-attributes (content-type, message-digest,
   *       signing-certificate-v2) üret + private key ile imzala.
   *   <li>Cert chain'i CMS {@code certificates} field'ına göm.
   *   <li>DER-encoded CMS bytes döndür ({@code encapsulate=false}: detached, içerik PDF'in
   *       byteRange'inde tutulur).
   * </ol>
   */
  @Override
  public byte[] sign(InputStream data) throws GeneralSecurityException {
    try {
      byte[] dataBytes = readAll(data);

      Attribute signingCertificateV2 = buildSigningCertificateV2Attribute();
      ASN1EncodableVector signedAttrs = new ASN1EncodableVector();
      signedAttrs.add(signingCertificateV2);
      AttributeTable signedAttrTable = new AttributeTable(signedAttrs);

      JcaSignerInfoGeneratorBuilder signerInfoBuilder =
          new JcaSignerInfoGeneratorBuilder(
                  new JcaDigestCalculatorProviderBuilder().setProvider(BC_PROVIDER).build())
              .setSignedAttributeGenerator(
                  new DefaultSignedAttributeTableGenerator(signedAttrTable));

      ContentSigner contentSigner = contentSignerSource.create();

      CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
      generator.addSignerInfoGenerator(signerInfoBuilder.build(contentSigner, signingCertificate));
      generator.addCertificates(new JcaCertStore(certificateChain));

      CMSSignedData cms = generator.generate(new CMSProcessableByteArray(dataBytes), false);
      byte[] encoded = cms.getEncoded();
      log.debug(
          "PAdES CMS üretildi: {} byte, signedAttrs=signingCertV2(IssuerSerial dahil), sigAlg={}",
          encoded.length,
          sigAlg.jcaSignatureAlgorithm);
      return encoded;
    } catch (GeneralSecurityException gse) {
      throw gse;
    } catch (Exception e) {
      throw new GeneralSecurityException("PAdES CMS üretimi başarısız: " + e.getMessage(), e);
    }
  }

  /**
   * iText {@code /Sig} dictionary'sine PAdES-CADES için ETSI SubFilter set eder.
   *
   * <ul>
   *   <li>{@code /Filter}: {@code Adobe.PPKLite} (Adobe-conformant; aynı zamanda eIDAS gereği)
   *   <li>{@code /SubFilter}: {@code ETSI.CAdES.detached} (PAdES-B-B; ETSI EN 319 142-1 §5)
   * </ul>
   */
  @Override
  public void modifySigningDictionary(PdfDictionary signDic) {
    signDic.put(PdfName.Filter, PdfName.Adobe_PPKLite);
    signDic.put(PdfName.SubFilter, PdfName.ETSI_CAdES_DETACHED);
  }

  /* ============================================================== */
  /* SigningCertificateV2 (RFC 5035 §3) — IssuerSerial DAHİL          */
  /* ============================================================== */

  /**
   * {@code id-aa-signingCertificateV2} attribute'ını eksiksiz kurar.
   *
   * <pre>
   *   SigningCertificateV2 ::= SEQUENCE {
   *       certs SEQUENCE OF ESSCertIDv2,
   *       policies SEQUENCE OF PolicyInformation OPTIONAL
   *   }
   *   ESSCertIDv2 ::= SEQUENCE {
   *       hashAlgorithm AlgorithmIdentifier DEFAULT id-sha256,
   *       certHash      OCTET STRING,
   *       issuerSerial  IssuerSerial OPTIONAL  ← bizim için ZORUNLU yazılır
   *   }
   * </pre>
   *
   * <p>Cert hash, agent'ın seçtiği imza digest'iyle (SHA-256 / SHA-384 / SHA-512) hesaplanır — RFC
   * 5035 §3 hashAlgorithm == imza digest'i kuralına uygun.
   */
  private Attribute buildSigningCertificateV2Attribute()
      throws GeneralSecurityException, CertificateEncodingException {
    AlgorithmIdentifier digestAlgId = new AlgorithmIdentifier(sigAlg.digestOid);
    byte[] certHash =
        MessageDigest.getInstance(sigAlg.jcaDigestName, BC_PROVIDER)
            .digest(signingCertificate.getEncoded());

    GeneralName issuerName =
        new GeneralName(
            X500Name.getInstance(signingCertificate.getIssuerX500Principal().getEncoded()));
    GeneralNames issuerNames = new GeneralNames(issuerName);
    IssuerSerial issuerSerial = new IssuerSerial(issuerNames, signingCertificate.getSerialNumber());

    ESSCertIDv2 essCertIdV2 = new ESSCertIDv2(digestAlgId, certHash, issuerSerial);
    SigningCertificateV2 signingCertV2 = new SigningCertificateV2(new ESSCertIDv2[] {essCertIdV2});

    return new Attribute(
        PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(signingCertV2));
  }

  /* ============================================================== */
  /* Helpers                                                          */
  /* ============================================================== */

  /** {@link ContentSigner} üretici — imza anında (signed attributes hazırken) çağrılır. */
  @FunctionalInterface
  private interface ContentSignerSource {
    ContentSigner create() throws Exception;
  }

  /**
   * BC {@link ContentSigner} → IAIK PKCS#11 köprüsü. CMS generator signed-attributes DER'ini {@link
   * #getOutputStream()}'e yazar; {@link #getSignature()} bu byte'ları kartta imzalatır (mekanizma
   * seçimi {@link IaikPkcs11Signer#signData} içinde: ham {@code CKM_RSA_PKCS} / {@code CKM_ECDSA}
   * öncelikli, reddedilirse birleşik mekanizma).
   *
   * <p>{@link ContentSigner#getSignature()} checked exception taşıyamaz; kart hataları (oturum
   * kaybı dahil) {@code RuntimeException} olarak — cause zinciri korunarak — yukarı akar, {@link
   * IaikPkcs11Signer#execute} kurtarma kararını cause zinciri üzerinden verir.
   */
  static final class CardContentSigner implements ContentSigner {
    private final IaikPkcs11Signer card;
    private final IaikPkcs11Signer.NativeSigningKey key;
    private final SigAlg sigAlg;
    private final AlgorithmIdentifier algorithmIdentifier;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    CardContentSigner(IaikPkcs11Signer card, IaikPkcs11Signer.NativeSigningKey key, SigAlg sigAlg) {
      this.card = card;
      this.key = key;
      this.sigAlg = sigAlg;
      this.algorithmIdentifier =
          new DefaultSignatureAlgorithmIdentifierFinder().find(sigAlg.jcaSignatureAlgorithm);
    }

    @Override
    public AlgorithmIdentifier getAlgorithmIdentifier() {
      return algorithmIdentifier;
    }

    @Override
    public OutputStream getOutputStream() {
      return buffer;
    }

    @Override
    public byte[] getSignature() {
      IaikPkcs11Signer.SignatureResult result =
          card.signData(key, sigAlg.jcaDigestName, buffer.toByteArray());
      log.debug(
          "PAdES kart imzası: mekanizma={}, sigAlg={}",
          result.getMechanismName(),
          sigAlg.jcaSignatureAlgorithm);
      byte[] signature = result.getSignature();
      return key.isEc() ? ecdsaRawToDer(signature) : signature;
    }
  }

  /**
   * PKCS#11 {@code CKM_ECDSA*} çıktısı ({@code R||S}, her biri eğri boyunda sabit uzunluk) → CMS /
   * X.509'un beklediği DER {@code ECDSA-Sig-Value ::= SEQUENCE { r INTEGER, s INTEGER }}.
   *
   * <p>Bazı sürücüler imzayı zaten DER döndürebilir; {@code 0x30} ile başlayan ve geçerli bir
   * iki-INTEGER'lı SEQUENCE olarak çözülebilen girdi olduğu gibi bırakılır.
   */
  static byte[] ecdsaRawToDer(byte[] raw) {
    if (raw == null || raw.length == 0) {
      throw new IllegalArgumentException("ECDSA imzası boş.");
    }
    if (looksLikeDerEcdsa(raw)) {
      return raw;
    }
    if (raw.length % 2 != 0) {
      throw new IllegalArgumentException(
          "ECDSA ham imza uzunluğu çift olmalı (R||S), gelen: " + raw.length);
    }
    int half = raw.length / 2;
    BigInteger r = new BigInteger(1, Arrays.copyOfRange(raw, 0, half));
    BigInteger s = new BigInteger(1, Arrays.copyOfRange(raw, half, raw.length));
    ASN1EncodableVector v = new ASN1EncodableVector();
    v.add(new ASN1Integer(r));
    v.add(new ASN1Integer(s));
    try {
      return new DERSequence(v).getEncoded(ASN1Encoding.DER);
    } catch (IOException e) {
      throw new IllegalStateException("ECDSA DER kodlaması başarısız: " + e.getMessage(), e);
    }
  }

  private static boolean looksLikeDerEcdsa(byte[] sig) {
    if (sig[0] != 0x30) {
      return false;
    }
    try {
      org.bouncycastle.asn1.ASN1Sequence seq = org.bouncycastle.asn1.ASN1Sequence.getInstance(sig);
      return seq.size() == 2
          && seq.getObjectAt(0) instanceof ASN1Integer
          && seq.getObjectAt(1) instanceof ASN1Integer
          && seq.getEncoded(ASN1Encoding.DER).length == sig.length;
    } catch (Exception e) {
      return false;
    }
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] tmp = new byte[8192];
    int n;
    while ((n = in.read(tmp)) > 0) {
      buf.write(tmp, 0, n);
    }
    return buf.toByteArray();
  }

  /**
   * Bir sertifikanın <b>public key</b> parametresine göre çözümlenmiş imza algoritması.
   *
   * <p>Server projesinin {@code DigestAlgorithmResolverService} mantığıyla bire bir uyumludur —
   * fark: DSS {@code SignatureAlgorithm} enum'una bağımlı değildir, saf BC OID + JCA isim çifti
   * kullanır.
   *
   * @see PadesCmsSigner sınıf javadoc'undaki "İmza algoritması seçimi" bölümü
   */
  static final class SigAlg {
    final ASN1ObjectIdentifier digestOid;
    final String jcaDigestName;
    final String jcaSignatureAlgorithm;
    final String label;

    private SigAlg(
        ASN1ObjectIdentifier digestOid,
        String jcaDigestName,
        String jcaSignatureAlgorithm,
        String label) {
      this.digestOid = digestOid;
      this.jcaDigestName = jcaDigestName;
      this.jcaSignatureAlgorithm = jcaSignatureAlgorithm;
      this.label = label;
    }

    /**
     * Public key tipine + EC için curve büyüklüğüne göre imza algoritmasını seçer.
     *
     * <p>Forced override (örn. property-driven SHA-256) gerekirse {@link #forced} yardımcısı
     * kullanılır.
     */
    static SigAlg forCertificate(X509Certificate cert) {
      if (cert == null) {
        return rsa(Digest.SHA256);
      }
      PublicKey pub = cert.getPublicKey();
      String alg = pub.getAlgorithm() == null ? "" : pub.getAlgorithm().toUpperCase(Locale.ROOT);
      if (pub instanceof ECKey || alg.contains("EC")) {
        Digest d = digestForEcCurve((ECKey) pub);
        return ec(d);
      }
      return rsa(Digest.SHA256);
    }

    /** Property-driven override (ileride {@code signing.digest.algorithm} desteği için). */
    static SigAlg forced(X509Certificate cert, Digest forcedDigest) {
      if (forcedDigest == null) {
        return forCertificate(cert);
      }
      PublicKey pub = cert == null ? null : cert.getPublicKey();
      String alg =
          (pub == null || pub.getAlgorithm() == null)
              ? "RSA"
              : pub.getAlgorithm().toUpperCase(Locale.ROOT);
      if (pub instanceof ECKey || alg.contains("EC")) {
        return ec(forcedDigest);
      }
      return rsa(forcedDigest);
    }

    private static Digest digestForEcCurve(ECKey ecKey) {
      if (ecKey == null || ecKey.getParams() == null || ecKey.getParams().getOrder() == null) {
        return Digest.SHA256;
      }
      int bits = ecKey.getParams().getOrder().bitLength();
      if (bits > 384) return Digest.SHA512;
      if (bits > 256) return Digest.SHA384;
      if (bits > 224) return Digest.SHA256;
      return Digest.SHA224;
    }

    private static SigAlg rsa(Digest d) {
      return new SigAlg(d.oid, d.jca, d.jca.replace("-", "") + "withRSA", "RSA-" + d.label());
    }

    private static SigAlg ec(Digest d) {
      return new SigAlg(d.oid, d.jca, d.jca.replace("-", "") + "withECDSA", "ECDSA-" + d.label());
    }

    @Override
    public String toString() {
      return label + "(" + jcaSignatureAlgorithm + ")";
    }
  }

  /** Desteklenen digest algoritmaları + OID + JCA isim eşlemesi. */
  enum Digest {
    SHA224("SHA-224", NISTObjectIdentifiers.id_sha224),
    SHA256("SHA-256", NISTObjectIdentifiers.id_sha256),
    SHA384("SHA-384", NISTObjectIdentifiers.id_sha384),
    SHA512("SHA-512", NISTObjectIdentifiers.id_sha512);

    final String jca;
    final ASN1ObjectIdentifier oid;

    Digest(String jca, ASN1ObjectIdentifier oid) {
      this.jca = jca;
      this.oid = oid;
    }

    String label() {
      return jca.replace("-", "");
    }
  }
}
