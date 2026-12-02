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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;

import javax.security.auth.x500.X500Principal;
import javax.xml.crypto.dom.DOMStructure;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.XMLObject;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.keyinfo.KeyInfo;
import javax.xml.crypto.dsig.keyinfo.KeyInfoFactory;
import javax.xml.crypto.dsig.keyinfo.X509Data;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.apache.xml.security.Init;
import org.apache.xml.security.signature.ObjectContainer;
import org.apache.xml.security.transforms.Transforms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import io.mersel.dss.agent.api.dtos.SignDocumentDto;
import io.mersel.dss.agent.api.exceptions.CauseChainExtractor;
import io.mersel.dss.agent.api.exceptions.SignatureOperationException;
import io.mersel.dss.agent.api.exceptions.SignerException;
import io.mersel.dss.agent.api.models.SignatureDiagnostics;
import io.mersel.dss.agent.api.services.certificate.CertificateChainBuilder;
import io.mersel.dss.agent.api.services.keystore.BouncyCastleSetup;
import io.mersel.dss.agent.api.services.keystore.IaikPkcs11Signer;
import io.mersel.dss.agent.api.services.keystore.Pkcs11MechanismProbe;
import io.mersel.dss.agent.api.services.keystore.Pkcs11Session;
import io.mersel.dss.agent.api.services.smartcard.SmartCardInfo;
import io.mersel.dss.agent.api.services.smartcard.SmartCardManager;
import io.mersel.dss.agent.api.services.smartcard.SmartCardReaderService;

/**
 * XAdES-BES imzalama servisi.
 *
 * <p>İki ayrı akış desteklenir:
 *
 * <ul>
 *   <li>{@link #signXmlDocument} — düz XML belgesini XAdES-BES enveloped imzayla imzalar.
 *   <li>{@link #signHrXmlCounterSignature} — <em>var olan</em> bir {@code &lt;ds:Signature&gt;}
 *       elementinin {@code SignatureValue}'su üzerine ETSI uyumlu {@code
 *       &lt;xades:CounterSignature&gt;} ekler.
 * </ul>
 *
 * <p>Akıllı kartta her iki akış da {@link IaikPkcs11Signer} üzerinden çalışır: DOM iskeleti Apache
 * Santuario ile kurulur, SignedInfo digest'i yazılımda hesaplanır ve kart tek bir {@code C_Sign}
 * ile imzalar. JDK SunPKCS11 provider'ı / xades4j keying provider'ı kullanılmaz; kartta işlem
 * sonrası açık PKCS#11 oturumu kalmaz ve oturum kaybında işlem otomatik tekrarlanır ({@link
 * IaikPkcs11Signer#execute}).
 *
 * <p>Sanal PKCS#12 (PFX) kartı yazılım anahtarıyla aynı DOM iskeletini kullanır; testler {@link
 * Pkcs11Session#wrapForTest} ile software keystore üzerinden counter-signature gövdesini çağırır.
 */
@Service
public class XadesService {

  private static final Logger log = LoggerFactory.getLogger(XadesService.class);

  static final String DS_NS = "http://www.w3.org/2000/09/xmldsig#";
  static final String XADES_NS = "http://uri.etsi.org/01903/v1.3.2#";

  /** SHA-384 digest URL (xmldsig-more). */
  static final String DIGEST_SHA384 = "http://www.w3.org/2001/04/xmldsig-more#sha384";
  /** ECDSA-SHA384 signature URL. */
  static final String SIG_ECDSA_SHA384 = "http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha384";
  /**
   * RSA-SHA256 signature URL. JDK 1.8 javax.xml.crypto.dsig.SignatureMethod'da constant olarak yok.
   */
  static final String SIG_RSA_SHA256 = "http://www.w3.org/2001/04/xmldsig-more#rsa-sha256";

  /** XAdES 1.3.2 — counter-signature Reference Type URI (parent {@code SignatureValue} hedefi). */
  static final String XADES_TYPE_COUNTERSIGNED_SIGNATURE =
      "http://uri.etsi.org/01903#CountersignedSignature";

  /** XAdES 1.3.2 — SignedProperties Reference Type URI. */
  static final String XADES_TYPE_SIGNED_PROPERTIES = "http://uri.etsi.org/01903#SignedProperties";

  /** Tanılama: akıllı kart imzası IAIK PKCS#11 (yazılım digest + tek C_Sign) ile atıldı. */
  static final String NATIVE_STRATEGY = "iaik-pkcs11";

  /**
   * XAdES {@code SigningTime} formatı: {@code 2026-05-20T16:43:15.486+03:00}. Millisaniye 3 hane
   * sabit; saniyenin altı yuvarlanmıyor sadece kırpılıyor.
   */
  private static final DateTimeFormatter XADES_SIGNING_TIME_FORMAT =
      new DateTimeFormatterBuilder()
          .append(DateTimeFormatter.ISO_LOCAL_DATE)
          .appendLiteral('T')
          .appendPattern("HH:mm:ss")
          .appendFraction(ChronoField.MILLI_OF_SECOND, 3, 3, true)
          .appendOffset("+HH:MM", "Z")
          .toFormatter(Locale.ROOT);

  private final SmartCardManager cardManager;
  private final CertificateChainBuilder chainBuilder;
  private final SmartCardReaderService readerService;
  private final io.mersel.dss.agent.api.services.virtualtoken.VirtualTokenRegistry
      virtualTokenRegistry;

  @Autowired
  public XadesService(
      SmartCardManager cardManager,
      CertificateChainBuilder chainBuilder,
      SmartCardReaderService readerService,
      io.mersel.dss.agent.api.services.virtualtoken.VirtualTokenRegistry virtualTokenRegistry) {
    this.cardManager = cardManager;
    this.chainBuilder = chainBuilder;
    this.readerService = readerService;
    this.virtualTokenRegistry = virtualTokenRegistry;
  }

  /* ================================================================== */
  /* Public API                                                          */
  /* ================================================================== */

  public byte[] signXmlDocument(SignDocumentDto dto) {
    // Sanal PKCS#12 (PFX) kartı: yazılım anahtarıyla BES imza (PIN yerine kayıtlı parola).
    io.mersel.dss.agent.api.services.virtualtoken.VirtualToken virtual =
        virtualTokenRegistry.find(dto.getTerminalName());
    if (virtual != null && virtual.isPkcs12()) {
      log.info(
          "XAdES-BES imzalama (sanal PFX kartı): terminal={}, certId={}",
          dto.getTerminalName(),
          dto.getCertificateId());
      SignatureDiagnostics diagSw = baseDiagnosticsFor(dto, null);
      byte[] xmlBytesSw = readBytes(dto);
      try {
        return doXadesBesSignSoftware(xmlBytesSw, virtual, dto.getCertificateId(), diagSw);
      } catch (SignerException known) {
        if (known.getDiagnostics() == null) {
          known.withDiagnostics(diagSw);
        }
        throw known;
      } catch (Exception e) {
        String code = classifySignatureFailure(e);
        String rootMsg = CauseChainExtractor.rootMessage(e);
        String msg =
            "XAdES-BES (PFX) imzalama başarısız: "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                + (rootMsg != null && !rootMsg.equals(e.getMessage()) ? " | root: " + rootMsg : "");
        throw (SignatureOperationException)
            new SignatureOperationException(code, msg, e).withDiagnostics(diagSw);
      }
    }

    Path libraryPath =
        cardManager.resolveLibrary(dto.getTerminalName(), dto.getPkcs11LibraryPath());
    log.info(
        "XAdES-BES imzalama: lib={}, terminal={}, certId={}",
        libraryPath,
        dto.getTerminalName(),
        dto.getCertificateId());

    SignatureDiagnostics diag = baseDiagnosticsFor(dto, libraryPath);
    byte[] xmlBytes = readBytes(dto);
    try {
      return signXadesBesOnCard(xmlBytes, libraryPath, dto.getCertificateId(), dto.getPin(), diag);
    } catch (SignerException known) {
      if (known.getDiagnostics() == null) {
        known.withDiagnostics(diag);
      }
      throw known;
    } catch (Exception e) {
      String code = classifySignatureFailure(e);
      String rootMsg = CauseChainExtractor.rootMessage(e);
      String msg =
          "XAdES-BES imzalama başarısız: "
              + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
              + (rootMsg != null && !rootMsg.equals(e.getMessage()) ? " | root: " + rootMsg : "");
      throw (SignatureOperationException)
          new SignatureOperationException(code, msg, e).withDiagnostics(diag);
    }
  }

  /**
   * Kart üzerinde XAdES-BES: {@link #doXadesBesSignNative} gövdesini kütüphane kilidi + oturum
   * kaybı kurtarması ({@link IaikPkcs11Signer#execute}) altında çalıştırır. Test dikişi (spy).
   */
  byte[] signXadesBesOnCard(
      final byte[] xmlBytes,
      final Path libraryPath,
      final String certIdentifier,
      final String pin,
      final SignatureDiagnostics diag)
      throws Exception {
    return IaikPkcs11Signer.execute(
        libraryPath,
        "xades-imza",
        () -> doXadesBesSignNative(xmlBytes, libraryPath, certIdentifier, pin, diag));
  }

  public byte[] signHrXmlCounterSignature(SignDocumentDto dto) {
    // Sanal PKCS#12 (PFX) kartı: counter-signature yazılım keystore üzerinden (PIN yerine parola).
    io.mersel.dss.agent.api.services.virtualtoken.VirtualToken virtual =
        virtualTokenRegistry.find(dto.getTerminalName());
    if (virtual != null && virtual.isPkcs12()) {
      log.info(
          "XAdES CounterSignature (sanal PFX kartı): terminal={}, certId={}",
          dto.getTerminalName(),
          dto.getCertificateId());
      SignatureDiagnostics diagSw = baseDiagnosticsFor(dto, null);
      try {
        return signHrCounterSignatureViaSoftware(virtual, dto, diagSw);
      } catch (SignerException known) {
        if (known.getDiagnostics() == null) {
          known.withDiagnostics(diagSw);
        }
        throw known;
      } catch (RuntimeException e) {
        String code = classifySignatureFailure(e);
        String rootMsg = CauseChainExtractor.rootMessage(e);
        String msg =
            "XAdES CounterSignature (PFX) başarısız: "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                + (rootMsg != null && !rootMsg.equals(e.getMessage()) ? " | root: " + rootMsg : "");
        throw (SignatureOperationException)
            new SignatureOperationException(code, msg, e).withDiagnostics(diagSw);
      }
    }

    Path libraryPath =
        cardManager.resolveLibrary(dto.getTerminalName(), dto.getPkcs11LibraryPath());
    log.info(
        "XAdES CounterSignature: lib={}, terminal={}, certId={}",
        libraryPath,
        dto.getTerminalName(),
        dto.getCertificateId());

    SignatureDiagnostics diag = baseDiagnosticsFor(dto, libraryPath);
    byte[] xmlBytes = readBytes(dto);
    try {
      return signCounterSignatureOnCard(
          xmlBytes, libraryPath, dto.getCertificateId(), dto.getPin(), diag);
    } catch (SignerException known) {
      if (known.getDiagnostics() == null) {
        known.withDiagnostics(diag);
      }
      throw known;
    } catch (Exception e) {
      String code = classifySignatureFailure(e);
      String rootMsg = CauseChainExtractor.rootMessage(e);
      String msg =
          "XAdES CounterSignature başarısız: "
              + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
              + (rootMsg != null && !rootMsg.equals(e.getMessage()) ? " | root: " + rootMsg : "");
      throw (SignatureOperationException)
          new SignatureOperationException(code, msg, e).withDiagnostics(diag);
    }
  }

  /**
   * Kart üzerinde counter-signature: {@link #doCounterSignatureNative} gövdesini kütüphane kilidi +
   * oturum kaybı kurtarması ({@link IaikPkcs11Signer#execute}) altında çalıştırır. Test dikişi
   * (spy).
   */
  byte[] signCounterSignatureOnCard(
      final byte[] xmlBytes,
      final Path libraryPath,
      final String certIdentifier,
      final String pin,
      final SignatureDiagnostics diag)
      throws Exception {
    return IaikPkcs11Signer.execute(
        libraryPath,
        "xades-karsi-imza",
        () -> doCounterSignatureNative(xmlBytes, libraryPath, certIdentifier, pin, diag));
  }

  /**
   * Sanal PKCS#12 (PFX) kartı için counter-signature: yüklenmiş software keystore'u {@link
   * Pkcs11Session#forPkcs12} ile sarmalayıp aynı {@link #signHrWithSession} gövdesini kullanır.
   * Kart firmware'i olmadığı için kart / PKCS#11 kısıtları (raw-only mekanizma vb.) burada yoktur.
   */
  byte[] signHrCounterSignatureViaSoftware(
      io.mersel.dss.agent.api.services.virtualtoken.VirtualToken token,
      SignDocumentDto dto,
      SignatureDiagnostics diag) {
    diag.setFallbackStrategy("software-pkcs12-pfx");
    mergeWarning(
        diag, "Counter-signature, yazılım PKCS#12 (PFX) anahtarı ile atıldı (kart kullanılmadı).");
    Pkcs11Session session = Pkcs11Session.forPkcs12(token.getKeyStore(), token.passwordString());
    RuntimeException bodyFailure = null;
    try {
      return signHrWithSession(session, dto, diag);
    } catch (RuntimeException re) {
      bodyFailure = re;
      if (re instanceof SignerException && ((SignerException) re).getDiagnostics() == null) {
        ((SignerException) re).withDiagnostics(diag);
      }
      throw re;
    } finally {
      try {
        session.close();
      } catch (RuntimeException closeFail) {
        if (bodyFailure != null) {
          bodyFailure.addSuppressed(closeFail);
        } else {
          log.warn("Pkcs11Session.close() başarısız (PFX counter-sig): {}", closeFail.toString());
        }
      }
    }
  }

  /* ================================================================== */
  /* Test-friendly mid-level entries                                     */
  /* ================================================================== */

  /**
   * Counter-signature için test/runtime ortak implementasyonu. Çağıran kişi {@link Pkcs11Session}'ı
   * kendisi yönetir ({@link Pkcs11Session#wrapForTest} ile software keystore de olabilir). Tanılama
   * bağlamı (terminal, ATR, cardType, lib) parametre olarak verilir; hata durumunda exception bu
   * bağlamı taşır.
   */
  public byte[] signHrWithSession(
      Pkcs11Session session, SignDocumentDto dto, SignatureDiagnostics baseDiag) {
    SignatureDiagnostics diag = baseDiag != null ? baseDiag : new SignatureDiagnostics();
    if (dto != null && diag.getTerminalName() == null) {
      diag.setTerminalName(dto.getTerminalName());
    }
    byte[] xmlBytes = readBytes(dto);
    String alias;
    try {
      alias = session.resolveAlias(dto.getCertificateId());
    } catch (Exception e) {
      throw (SignatureOperationException)
          new SignatureOperationException(
                  "Counter-signature için sertifika çözülemedi: " + e.getMessage(), e)
              .withDiagnostics(diag);
    }
    PrivateKey privateKey = session.getPrivateKey(alias);
    Certificate[] chain = chainBuilder.build(session.getCertificateChain(alias));

    try {
      X509Certificate signingCert = (X509Certificate) chain[0];
      diag.setKeyAlgorithm(signingCert.getPublicKey().getAlgorithm());
      return doCounterSignature(xmlBytes, privateKey, chain);
    } catch (Exception e) {
      String code = classifySignatureFailure(e);
      String rootMsg = CauseChainExtractor.rootMessage(e);
      String msg =
          "XAdES CounterSignature başarısız: "
              + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
              + (rootMsg != null && !rootMsg.equals(e.getMessage()) ? " | root: " + rootMsg : "");
      throw (SignatureOperationException)
          new SignatureOperationException(code, msg, e).withDiagnostics(diag);
    }
  }

  /* ================================================================== */
  /* XAdES-BES — akıllı kart (IAIK PKCS#11)                              */
  /* ================================================================== */

  /**
   * Akıllı kartta XAdES-BES enveloped imza üretir ({@link IaikPkcs11Signer}, doğrudan PKCS#11). Tek
   * bir PKCS#11 oturumu açılır, login olunur, imza atılır ve oturum kapatılır.
   *
   * <p>Sertifika {@link IaikPkcs11Signer#findSigningKey} ile CKA_LABEL / CKA_ID / X.509 serial /
   * SHA-1 thumbprint üzerinden bulunur; aynı CKA_ID'yi paylaşan birden çok private key (NES Bulut /
   * Kamu SM SIGN0 + SIGN1) {@code CKA_SIGN=TRUE} + {@code CKA_KEY_TYPE} ile ayrıştırılır.
   *
   * <p>İmza oluşumu:
   *
   * <ol>
   *   <li>Apache Santuario {@code XMLSignature} ile manuel DOM iskeleti kurulur (Reference =
   *       enveloped + signedProps; KeyInfo = X509Data + KeyValue; Object = QualifyingProperties).
   *   <li>{@code SignedInfo.generateDigestValues()} her {@code Reference} için canonical-octet →
   *       digest hesaplar (PrivateKey gerektirmez).
   *   <li>{@code SignedInfo.getCanonicalizedOctetStream()} ile SignedInfo'nun canonical bytes'ı
   *       alınır ve {@link IaikPkcs11Signer#signData} ile SHA-256 (RSA) / SHA-384 (EC) olarak
   *       imzalanır: tercihen yazılım digest + {@code CKM_RSA_PKCS} (DigestInfo) / {@code
   *       CKM_ECDSA}; kart yalnız birleşik mekanizma sunuyorsa {@code CKM_SHA256_RSA_PKCS} / {@code
   *       CKM_ECDSA_SHA384}. Çok parçalı {@code C_SignUpdate} kullanılmaz.
   *   <li>Ham PKCS#1 v1.5 (RSA) veya R||S (ECDSA) imza Base64'lenip {@code <ds:SignatureValue>}
   *       içine yazılır.
   * </ol>
   */
  byte[] doXadesBesSignNative(
      byte[] xmlBytes,
      Path libraryPath,
      String certIdentifier,
      String pin,
      SignatureDiagnostics diag)
      throws Exception {
    BouncyCastleSetup.ensureRegistered();
    Init.init();

    try (IaikPkcs11Signer signer =
        IaikPkcs11Signer.open(libraryPath, pin, diag.getTerminalName())) {
      populateTokenDiagnostics(signer, diag);
      IaikPkcs11Signer.NativeSigningKey nativeKey = signer.findSigningKey(certIdentifier);
      X509Certificate signingCert = nativeKey.getCertificate();
      boolean ec = nativeKey.isEc() || isEcdsa(signingCert);

      String c14nUrl = Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS;
      String digestUrl = ec ? DIGEST_SHA384 : DigestMethod.SHA256;
      String sigUrl = ec ? SIG_ECDSA_SHA384 : SIG_RSA_SHA256;
      String digestJca = ec ? "SHA-384" : "SHA-256";

      diag.setKeyAlgorithm(ec ? "EC" : "RSA");
      try {
        diag.setKeySize(estimateKeySizeBits(signingCert));
      } catch (RuntimeException ignore) {
        /* tanılama best-effort */
      }
      diag.setAttemptedSignatureAlgorithm(sigUrl);
      diag.setFallbackStrategy(NATIVE_STRATEGY);

      Document document = parseXml(xmlBytes);
      String sigValueId = "Signature-Value-Id-" + UUID.randomUUID();
      org.apache.xml.security.signature.XMLSignature santSig =
          buildXadesBesSkeleton(document, signingCert, sigUrl, digestUrl, c14nUrl);

      // Reference DigestValues hesapla (PrivateKey'siz)
      santSig.getSignedInfo().generateDigestValues();

      // SignedInfo canonical bytes → kart imzası (mekanizma seçimi IaikPkcs11Signer#signData'da)
      byte[] siCanonical = santSig.getSignedInfo().getCanonicalizedOctetStream();
      IaikPkcs11Signer.SignatureResult signed = signer.signData(nativeKey, digestJca, siCanonical);
      recordMechanism(diag, signed);
      byte[] rawSignature = signed.getSignature();

      // <ds:SignatureValue Id="..."> içine inject. Santuario varsayılan olarak SignatureValue
      // elementini SignedInfo'dan sonra append eder; Id'ini de güncelleyelim.
      NodeList svList = santSig.getElement().getElementsByTagNameNS(DS_NS, "SignatureValue");
      if (svList.getLength() == 0) {
        throw new SignatureOperationException(
            "Santuario XMLSignature iskeletinde <ds:SignatureValue> bulunamadı.");
      }
      Element svEl = (Element) svList.item(0);
      svEl.setAttribute("Id", sigValueId);
      svEl.setTextContent(Base64.getEncoder().encodeToString(rawSignature));

      // SignatureValue burada JDK Base64 (line break'siz) ile yazılıyor; ancak X509Certificate
      // text node'u Santuario `addKeyInfo` üzerinden geliyor ve MIME 76-char CRLF taşıyor.
      // Tüm imza subtree'sini standart LF wrap'ine normalize et.
      rewrapBase64InSignatureSubtree(document.getDocumentElement());
      return serialise(document);
    }
  }

  /**
   * {@code doXadesBesSignNative} ve {@code doXadesBesSignSoftware} tarafından paylaşılan XAdES-BES
   * DOM iskeletini kurar: enveloped + SignedProperties Reference'ları, KeyInfo (X509Data +
   * KeyValue) ve {@code Object/QualifyingProperties/SignedProperties}. İmza değeri ({@code
   * SignatureValue}) <b>henüz</b> yazılmaz; çağıran ya yazılım digest + native {@code C_Sign}
   * (PKCS#11) ya da {@code santSig.sign(privateKey)} (software PFX) ile doldurur.
   */
  org.apache.xml.security.signature.XMLSignature buildXadesBesSkeleton(
      Document document,
      X509Certificate signingCert,
      String sigUrl,
      String digestUrl,
      String c14nUrl)
      throws Exception {
    Element root = document.getDocumentElement();

    String sigId = "MerselSig-" + UUID.randomUUID().toString().replaceAll("-", "").substring(0, 12);
    String objectId = "Object-Id-" + UUID.randomUUID();
    String signedPropsId = "Signed-Properties-Id-" + UUID.randomUUID();
    String signedPropsRefId = "Reference-Id-" + UUID.randomUUID();
    String envelopedRefId = "Reference-Id-" + UUID.randomUUID();

    org.apache.xml.security.signature.XMLSignature santSig =
        new org.apache.xml.security.signature.XMLSignature(document, "", sigUrl, c14nUrl);
    santSig.setId(sigId);
    root.appendChild(santSig.getElement());

    // Reference 1: URI="" with EnvelopedSignatureTransform
    Transforms tfsEnveloped = new Transforms(document);
    tfsEnveloped.addTransform(Transforms.TRANSFORM_ENVELOPED_SIGNATURE);
    santSig.addDocument("", tfsEnveloped, digestUrl, envelopedRefId, null);

    // Reference 2: URI="#signedPropsId" with c14n transform; Type = SignedProperties
    Transforms tfsSp = new Transforms(document);
    tfsSp.addTransform(Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS);
    santSig.addDocument(
        "#" + signedPropsId, tfsSp, digestUrl, signedPropsRefId, XADES_TYPE_SIGNED_PROPERTIES);

    // KeyInfo: <ds:X509Data><ds:X509Certificate> +
    // <ds:KeyValue><ds:RSAKeyValue|dsig11:ECKeyValue>
    // Santuario `KeyInfo.add(PublicKey)` instanceof dispatch ile RSAKeyValue / ECKeyValue üretir.
    santSig.addKeyInfo(signingCert);
    santSig.addKeyInfo(signingCert.getPublicKey());

    // Object/QualifyingProperties/SignedProperties (counter-sig path'iyle aynı şablon)
    ObjectContainer obj = new ObjectContainer(document);
    obj.setId(objectId);
    Element qualifyingProps = buildQualifyingProperties(document, sigId, signedPropsId);
    Element signedPropsEl = (Element) qualifyingProps.getFirstChild();
    populateSignedProperties(document, signedPropsEl, signingCert, digestUrl);
    obj.getElement().appendChild(qualifyingProps);
    santSig.appendObject(obj);

    return santSig;
  }

  /* ================================================================== */
  /* XAdES-BES software (PKCS#12 / PFX) sign path                        */
  /* ================================================================== */

  /**
   * Sanal PKCS#12 (PFX) kartı için XAdES-BES enveloped imza üretir. PKCS#11 native yoluyla <b>bire
   * bir aynı</b> DOM iskeletini ({@link #buildXadesBesSkeleton}) kullanır; tek fark imza değerini
   * Apache Santuario'nun {@code XMLSignature.sign(PrivateKey)} çağrısının yazılım anahtarı ile
   * üretmesidir (ECDSA için R||S kodlaması dahil). Kart firmware'ine özgü raw-only / PSS
   * patolojileri yazılım yolunda oluşmaz.
   *
   * @param identifier sertifika seçici (alias / X.509 serial / SHA-1 thumbprint)
   */
  byte[] doXadesBesSignSoftware(
      byte[] xmlBytes,
      io.mersel.dss.agent.api.services.virtualtoken.VirtualToken token,
      String identifier,
      SignatureDiagnostics diag)
      throws Exception {
    BouncyCastleSetup.ensureRegistered();
    Init.init();

    try (Pkcs11Session session =
        Pkcs11Session.forPkcs12(token.getKeyStore(), token.passwordString())) {
      String alias = session.resolveAlias(identifier);
      PrivateKey privateKey = session.getPrivateKey(alias);
      Certificate[] rawChain = session.getCertificateChain(alias);
      X509Certificate signingCert = (X509Certificate) rawChain[0];
      boolean ec = isEcdsa(signingCert);

      String c14nUrl = Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS;
      String digestUrl = ec ? DIGEST_SHA384 : DigestMethod.SHA256;
      String sigUrl = ec ? SIG_ECDSA_SHA384 : SIG_RSA_SHA256;

      diag.setKeyAlgorithm(ec ? "EC" : "RSA");
      try {
        diag.setKeySize(estimateKeySizeBits(signingCert));
      } catch (RuntimeException ignore) {
        /* tanılama best-effort */
      }
      diag.setAttemptedSignatureAlgorithm(sigUrl);
      diag.setResolvedJcaSignature(ec ? "SHA384withECDSA" : "SHA256withRSA");
      diag.setFallbackStrategy("software-pkcs12-pfx");
      mergeWarning(
          diag, "İmza, yazılım PKCS#12 (PFX) anahtarı ile atıldı (akıllı kart kullanılmadı).");

      Document document = parseXml(xmlBytes);
      org.apache.xml.security.signature.XMLSignature santSig =
          buildXadesBesSkeleton(document, signingCert, sigUrl, digestUrl, c14nUrl);

      // Santuario SignedInfo digest'lerini hesaplar + yazılım anahtarıyla imzalar (EC → R||S).
      santSig.sign(privateKey);

      NodeList svList = santSig.getElement().getElementsByTagNameNS(DS_NS, "SignatureValue");
      if (svList.getLength() > 0) {
        ((Element) svList.item(0)).setAttribute("Id", "Signature-Value-Id-" + UUID.randomUUID());
      }
      rewrapBase64InSignatureSubtree(document.getDocumentElement());
      return serialise(document);
    }
  }

  /** RSA cert'i için modül bit'leri; EC cert için field bit'leri. Tanılama best-effort. */
  static Integer estimateKeySizeBits(X509Certificate cert) {
    java.security.PublicKey pk = cert.getPublicKey();
    if (pk instanceof java.security.interfaces.RSAPublicKey) {
      return ((java.security.interfaces.RSAPublicKey) pk).getModulus().bitLength();
    }
    if (pk instanceof java.security.interfaces.ECPublicKey) {
      java.security.interfaces.ECPublicKey ec = (java.security.interfaces.ECPublicKey) pk;
      return ec.getParams().getCurve().getField().getFieldSize();
    }
    return null;
  }

  /**
   * Kart açıkken token meta'sını ve mekanizma listesini tanılamaya yansıtır (ek oturum açmadan).
   * Best-effort: okunamayan alanlar boş kalır.
   */
  static void populateTokenDiagnostics(IaikPkcs11Signer card, SignatureDiagnostics diag) {
    if (card == null || diag == null) {
      return;
    }
    try {
      IaikPkcs11Signer.TokenDetails td = card.tokenDetails();
      if (td != null) {
        diag.setTokenLabel(td.getLabel());
        diag.setTokenManufacturerId(td.getManufacturerId());
        diag.setTokenModel(td.getModel());
        diag.setTokenFirmwareVersion(td.getFirmwareVersion());
        diag.setTokenHardwareVersion(td.getHardwareVersion());
        diag.setTokenSerialMasked(Pkcs11MechanismProbe.maskSerial(td.getSerialNumber()));
      }
      long[] mechs = card.mechanismList();
      if (mechs.length > 0) {
        java.util.List<String> names = new java.util.ArrayList<String>(mechs.length);
        for (long m : mechs) {
          names.add(IaikPkcs11Signer.mechanismName(m));
        }
        diag.setTokenMechanisms(names);
      }
    } catch (RuntimeException ignore) {
      // Tanılama imzayı asla düşürmemeli.
    }
  }

  /** Kartın fiilen kullandığı mekanizmayı tanılamaya yazar. */
  private static void recordMechanism(
      SignatureDiagnostics diag, IaikPkcs11Signer.SignatureResult signed) {
    diag.setResolvedPkcs11Mechanism(signed.getMechanismName());
    boolean raw =
        signed.getMechanism() == IaikPkcs11Signer.CKM_RSA_PKCS
            || signed.getMechanism() == IaikPkcs11Signer.CKM_ECDSA;
    diag.setResolvedJcaSignature(raw ? "RAW-SOFT-DIGEST" : "CARD-DIGEST");
  }

  /** Mevcut uyarı listesine ekleme yapar (immutable list olduğu için kopya alıp set eder). */
  private static void mergeWarning(SignatureDiagnostics diag, String warning) {
    if (diag == null || warning == null) return;
    java.util.List<String> next = new java.util.ArrayList<String>();
    if (diag.getWarnings() != null) {
      next.addAll(diag.getWarnings());
    }
    if (!next.contains(warning)) {
      next.add(warning);
    }
    diag.setWarnings(next);
  }

  /** İmzacı sertifikanın public key'i EC mi? (RSA değilse ve algoritma adı "EC" içeriyorsa.) */
  static boolean isEcdsa(X509Certificate cert) {
    if (cert == null || cert.getPublicKey() == null) return false;
    String algo = cert.getPublicKey().getAlgorithm();
    if (algo == null) return false;
    String upper = algo.toUpperCase(Locale.ROOT);
    return upper.contains("EC") && !upper.contains("RSA");
  }

  /* ================================================================== */
  /* XAdES Counter-signature implementation                              */
  /* ================================================================== */

  /**
   * Var olan {@code <ds:Signature>}'ın {@code <ds:SignatureValue>}'su üzerine ETSI XAdES-BES uyumlu
   * bir {@code <xades:CounterSignature>} ekler.
   *
   * <p>Üretilen counter-signature, kendi başına eksiksiz bir XAdES-BES imzasıdır:
   *
   * <ul>
   *   <li>{@code SignedInfo} iki {@code Reference} içerir:
   *       <ul>
   *         <li>Kendi {@code SignedProperties}'i hedefler — Type = {@code
   *             http://uri.etsi.org/01903#SignedProperties}.
   *         <li>Karşı imzalanan {@code SignatureValue}'u hedefler — Type = {@code
   *             http://uri.etsi.org/01903#CountersignedSignature}, c14n WithComments transform.
   *       </ul>
   *   <li>{@code KeyInfo} sadece imzacı sertifikasını içerir.
   *   <li>{@code Object/QualifyingProperties} altında {@code SignedProperties} ( {@code
   *       SigningTime} + {@code SigningCertificate}: CertDigest + IssuerSerial) bulunur.
   * </ul>
   *
   * <p>İmzacı sertifikası RSA ise {@code RSA-SHA256 / SHA-256}, ECDSA ise {@code ECDSA-SHA384 /
   * SHA-384} kullanılır. {@code DOMSignContext}'e {@code ds} ve {@code xades} prefix'leri
   * sabitlenir; böylece üretilen XML İmzager Kurumsal gibi araçlarda XAdES profilinde
   * doğrulanabilir hale gelir.
   */
  byte[] doCounterSignature(byte[] xmlBytes, PrivateKey privateKey, Certificate[] chain)
      throws Exception {
    Document doc = parseXml(xmlBytes);

    NodeList sigs = doc.getElementsByTagNameNS(DS_NS, "Signature");
    if (sigs.getLength() == 0) {
      throw new IllegalArgumentException(
          "XML'de imzalanacak <ds:Signature> bulunamadı (counter-sig için zorunlu).");
    }
    Element existingSig = (Element) sigs.item(0);

    Element parentSigValueEl = findChildSignatureValue(existingSig);
    if (parentSigValueEl == null) {
      throw new IllegalArgumentException("Mevcut <ds:Signature> içinde <ds:SignatureValue> yok.");
    }

    // Karşı imzalanacak SignatureValue'a XML ID garantisi (URI fragment dereferencing için)
    String parentSigValueId = parentSigValueEl.getAttribute("Id");
    if (parentSigValueId == null || parentSigValueId.isEmpty()) {
      parentSigValueId = "Signature-Value-Id-" + UUID.randomUUID();
      parentSigValueEl.setAttribute("Id", parentSigValueId);
    }
    parentSigValueEl.setIdAttribute("Id", true);

    Element ussp = findOrCreateUnsignedSignatureProperties(existingSig, doc);

    Element counterSig = doc.createElementNS(XADES_NS, "xades:CounterSignature");
    ussp.appendChild(counterSig);

    // Counter-signature'a ait Id'ler — örnek dokümanla aynı isim şablonu, hot-path kısa-vadede.
    String counterSigId = "Signature-Id-" + UUID.randomUUID();
    String counterSigValueId = "Signature-Value-Id-" + UUID.randomUUID();
    String signedPropsId = "Signed-Properties-Id-" + UUID.randomUUID();
    String objectId = "Object-Id-" + UUID.randomUUID();
    String signedPropsRefId = "Reference-Id-" + UUID.randomUUID();
    String counterRefId = "Reference-Id-" + UUID.randomUUID();

    // Algoritma seçimi: RSA-2048 NES = RSA-SHA256 / SHA-256, ECDSA = ECDSA-SHA384 / SHA-384
    X509Certificate signingCert = (X509Certificate) chain[0];
    boolean ecdsa = isEcdsa(signingCert);
    String digestUrl = ecdsa ? DIGEST_SHA384 : DigestMethod.SHA256;
    String sigUrl = ecdsa ? SIG_ECDSA_SHA384 : SIG_RSA_SHA256;

    // 1) QualifyingProperties / SignedProperties DOM ağacını kur — JSR 105 XMLObject içine
    //    DOMStructure olarak konacak. SignedProperties'in Id attribute'unu XML ID olarak işaretle
    // ki
    //    Reference URI="#signedPropsId" digest hesaplanırken dereferencing düşmesin.
    Element qualifyingProps = buildQualifyingProperties(doc, counterSigId, signedPropsId);
    Element signedPropsEl = (Element) qualifyingProps.getFirstChild();
    populateSignedProperties(doc, signedPropsEl, signingCert, digestUrl);

    XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");

    DOMStructure qpStruct = new DOMStructure(qualifyingProps);
    XMLObject xmlObject =
        fac.newXMLObject(Collections.singletonList(qpStruct), objectId, null, null);

    // 2) İki Reference (XAdES-BES: kendi SignedProperties + karşı imzalanan SignatureValue)
    Reference signedPropsRef =
        fac.newReference(
            "#" + signedPropsId,
            fac.newDigestMethod(digestUrl, null),
            null,
            XADES_TYPE_SIGNED_PROPERTIES,
            signedPropsRefId);

    Reference counterRef =
        fac.newReference(
            "#" + parentSigValueId,
            fac.newDigestMethod(digestUrl, null),
            Collections.singletonList(
                fac.newTransform(
                    CanonicalizationMethod.INCLUSIVE_WITH_COMMENTS, (TransformParameterSpec) null)),
            XADES_TYPE_COUNTERSIGNED_SIGNATURE,
            counterRefId);

    SignedInfo si =
        fac.newSignedInfo(
            fac.newCanonicalizationMethod(
                CanonicalizationMethod.INCLUSIVE_WITH_COMMENTS, (C14NMethodParameterSpec) null),
            fac.newSignatureMethod(sigUrl, null),
            Arrays.asList(signedPropsRef, counterRef));

    // 3) KeyInfo — imzacı sertifikası + KeyValue (RSA/EC public key) ile zenginleştirilir.
    //
    // Cert public key tipine göre KeyInfo yapısı:
    //   - RSA: <ds:KeyValue><ds:RSAKeyValue><ds:Modulus/><ds:Exponent/>
    //   - EC : <ds:KeyValue><dsig11:ECKeyValue><dsig11:NamedCurve URI="urn:oid:..."/>
    //          <dsig11:PublicKey>...</dsig11:PublicKey></dsig11:ECKeyValue></ds:KeyValue>
    //
    // JSR 105 `KeyInfoFactory.newKeyValue(PublicKey)` alt katmanda xmlsec
    // `KeyValue(Document, PublicKey)` ctor'una yönlenir; ctor `instanceof RSAPublicKey`
    // (→ <ds:RSAKeyValue>) ve `instanceof ECPublicKey` (→ <dsig11:ECKeyValue>) branch'lerini
    // otomatik kurar (`org.apache.xml.security.keys.content.KeyValue` line 92-115). TÜBİTAK
    // XAdES uygulama kılavuzu KeyInfo'da KeyValue blogu da bekler; BES iskeletiyle
    // (`buildXadesBesSkeleton` → `addKeyInfo(PublicKey)`) parite sağlanır.
    KeyInfoFactory kif = fac.getKeyInfoFactory();
    X509Data x509Data = kif.newX509Data(Collections.<Object>singletonList(signingCert));
    javax.xml.crypto.dsig.keyinfo.KeyValue keyValue = kif.newKeyValue(signingCert.getPublicKey());
    KeyInfo ki = kif.newKeyInfo(Arrays.asList(x509Data, keyValue));

    // 4) XMLSignature — Id ve SignatureValue Id explicit, Object listesi içeride QP taşıyor
    javax.xml.crypto.dsig.XMLSignature xmlSig =
        fac.newXMLSignature(
            si, ki, Collections.singletonList(xmlObject), counterSigId, counterSigValueId);

    DOMSignContext sc = new DOMSignContext(privateKey, counterSig);
    sc.putNamespacePrefix(DS_NS, "ds");
    sc.putNamespacePrefix(XADES_NS, "xades");

    xmlSig.sign(sc);

    // Sadece counter-signature subtree'sinde rewrap yapıyoruz; parent imzanın c14n parity'sini
    // korumak için onun text node'larına dokunmuyoruz (zaten counter-sign'dan ÖNCE parent imza
    // doğrulanmış / digest'lenmiş; mutasyon riski almıyoruz).
    rewrapBase64InSignatureSubtree(counterSig);
    return serialise(doc);
  }

  /**
   * {@link #doCounterSignature}'ın akıllı kart karşılığı: JSR-105 {@code DOMSignContext} PrivateKey
   * imzası yerine {@link IaikPkcs11Signer} ile doğrudan PKCS#11 ({@code C_SignInit + C_Sign})
   * counter-signature üretir.
   *
   * <p>Üretilen XAdES-BES counter-signature {@link #doCounterSignature} ile <b>bire bir aynı
   * yapısaldır</b>: SignedInfo c14n = inclusive-with-comments; iki Reference (kendi
   * SignedProperties — transform yok, Type=SignedProperties; karşı imzalanan SignatureValue —
   * inclusive-with-comments c14n transform, Type=CountersignedSignature); KeyInfo = X509Data +
   * KeyValue; Object/QualifyingProperties/SignedProperties (SigningTime + SigningCertificate). Tek
   * fark imzanın {@link IaikPkcs11Signer#signData} (yazılım digest + tek {@code C_Sign}) ile
   * atılmasıdır.
   */
  byte[] doCounterSignatureNative(
      byte[] xmlBytes,
      Path libraryPath,
      String certIdentifier,
      String pin,
      SignatureDiagnostics diag)
      throws Exception {
    BouncyCastleSetup.ensureRegistered();
    Init.init();

    try (IaikPkcs11Signer signer =
        IaikPkcs11Signer.open(libraryPath, pin, diag.getTerminalName())) {
      populateTokenDiagnostics(signer, diag);
      IaikPkcs11Signer.NativeSigningKey nativeKey = signer.findSigningKey(certIdentifier);
      X509Certificate signingCert = nativeKey.getCertificate();
      boolean ec = nativeKey.isEc() || isEcdsa(signingCert);

      String digestUrl = ec ? DIGEST_SHA384 : DigestMethod.SHA256;
      String sigUrl = ec ? SIG_ECDSA_SHA384 : SIG_RSA_SHA256;
      String digestJca = ec ? "SHA-384" : "SHA-256";

      diag.setKeyAlgorithm(ec ? "EC" : "RSA");
      try {
        diag.setKeySize(estimateKeySizeBits(signingCert));
      } catch (RuntimeException ignore) {
        /* tanılama best-effort */
      }
      diag.setAttemptedSignatureAlgorithm(sigUrl);
      diag.setFallbackStrategy(NATIVE_STRATEGY);

      Document doc = parseXml(xmlBytes);

      NodeList sigs = doc.getElementsByTagNameNS(DS_NS, "Signature");
      if (sigs.getLength() == 0) {
        throw new IllegalArgumentException(
            "XML'de imzalanacak <ds:Signature> bulunamadı (counter-sig için zorunlu).");
      }
      Element existingSig = (Element) sigs.item(0);

      Element parentSigValueEl = findChildSignatureValue(existingSig);
      if (parentSigValueEl == null) {
        throw new IllegalArgumentException("Mevcut <ds:Signature> içinde <ds:SignatureValue> yok.");
      }
      // Karşı imzalanacak SignatureValue'a XML ID garantisi (URI fragment dereferencing için).
      String parentSigValueId = parentSigValueEl.getAttribute("Id");
      if (parentSigValueId == null || parentSigValueId.isEmpty()) {
        parentSigValueId = "Signature-Value-Id-" + UUID.randomUUID();
        parentSigValueEl.setAttribute("Id", parentSigValueId);
      }
      parentSigValueEl.setIdAttribute("Id", true);

      Element ussp = findOrCreateUnsignedSignatureProperties(existingSig, doc);
      Element counterSig = doc.createElementNS(XADES_NS, "xades:CounterSignature");
      ussp.appendChild(counterSig);

      String counterSigId = "Signature-Id-" + UUID.randomUUID();
      String counterSigValueId = "Signature-Value-Id-" + UUID.randomUUID();
      String signedPropsId = "Signed-Properties-Id-" + UUID.randomUUID();
      String objectId = "Object-Id-" + UUID.randomUUID();
      String signedPropsRefId = "Reference-Id-" + UUID.randomUUID();
      String counterRefId = "Reference-Id-" + UUID.randomUUID();

      // SignedInfo c14n = inclusive WithComments (JSR-105 doCounterSignature ile paritede).
      org.apache.xml.security.signature.XMLSignature santSig =
          new org.apache.xml.security.signature.XMLSignature(
              doc, "", sigUrl, Transforms.TRANSFORM_C14N_WITH_COMMENTS);
      santSig.setId(counterSigId);
      counterSig.appendChild(santSig.getElement());

      // Reference 1: kendi SignedProperties — transform YOK, Type=SignedProperties.
      santSig.addDocument(
          "#" + signedPropsId, null, digestUrl, signedPropsRefId, XADES_TYPE_SIGNED_PROPERTIES);

      // Reference 2: karşı imzalanan SignatureValue — inclusive-with-comments c14n transform,
      // Type=CountersignedSignature.
      Transforms counterTfs = new Transforms(doc);
      counterTfs.addTransform(Transforms.TRANSFORM_C14N_WITH_COMMENTS);
      santSig.addDocument(
          "#" + parentSigValueId,
          counterTfs,
          digestUrl,
          counterRefId,
          XADES_TYPE_COUNTERSIGNED_SIGNATURE);

      // KeyInfo: <ds:X509Data><ds:X509Certificate> + <ds:KeyValue> (instanceof dispatch ile
      // RSAKeyValue / ECKeyValue).
      santSig.addKeyInfo(signingCert);
      santSig.addKeyInfo(signingCert.getPublicKey());

      // Object/QualifyingProperties/SignedProperties (BES native path'iyle aynı şablon).
      ObjectContainer obj = new ObjectContainer(doc);
      obj.setId(objectId);
      Element qualifyingProps = buildQualifyingProperties(doc, counterSigId, signedPropsId);
      Element signedPropsEl = (Element) qualifyingProps.getFirstChild();
      populateSignedProperties(doc, signedPropsEl, signingCert, digestUrl);
      obj.getElement().appendChild(qualifyingProps);
      santSig.appendObject(obj);

      // Reference DigestValue'ları hesapla (PrivateKey'siz).
      santSig.getSignedInfo().generateDigestValues();

      // SignedInfo canonical bytes → kart imzası (mekanizma seçimi IaikPkcs11Signer#signData'da)
      byte[] siCanonical = santSig.getSignedInfo().getCanonicalizedOctetStream();
      IaikPkcs11Signer.SignatureResult signed = signer.signData(nativeKey, digestJca, siCanonical);
      recordMechanism(diag, signed);
      byte[] rawSignature = signed.getSignature();

      NodeList svList = santSig.getElement().getElementsByTagNameNS(DS_NS, "SignatureValue");
      if (svList.getLength() == 0) {
        throw new SignatureOperationException(
            "Santuario XMLSignature iskeletinde <ds:SignatureValue> bulunamadı.");
      }
      Element svEl = (Element) svList.item(0);
      svEl.setAttribute("Id", counterSigValueId);
      svEl.setTextContent(Base64.getEncoder().encodeToString(rawSignature));

      // Sadece counter-signature subtree'sinde rewrap — parent imzanın c14n parity'sini koru.
      rewrapBase64InSignatureSubtree(counterSig);
      return serialise(doc);
    }
  }

  /**
   * {@code <xades:QualifyingProperties Target="#sigId"><xades:SignedProperties Id="...">}
   * iskeletini üretir. {@code SignedProperties}'in {@code Id} attribute'u XML ID olarak
   * işaretlenir.
   */
  private static Element buildQualifyingProperties(
      Document doc, String counterSigId, String signedPropsId) {
    Element qp = doc.createElementNS(XADES_NS, "xades:QualifyingProperties");
    qp.setAttribute("Target", "#" + counterSigId);
    Element sp = doc.createElementNS(XADES_NS, "xades:SignedProperties");
    sp.setAttribute("Id", signedPropsId);
    sp.setIdAttribute("Id", true);
    qp.appendChild(sp);
    return qp;
  }

  /**
   * {@code SignedProperties} altına {@code SignedSignatureProperties} kurarak {@code SigningTime} +
   * {@code SigningCertificate} (CertDigest + IssuerSerial) yerleştirir.
   */
  private static void populateSignedProperties(
      Document doc, Element signedProps, X509Certificate signingCert, String digestUrl)
      throws Exception {
    Element ssp = doc.createElementNS(XADES_NS, "xades:SignedSignatureProperties");
    signedProps.appendChild(ssp);

    Element signingTime = doc.createElementNS(XADES_NS, "xades:SigningTime");
    signingTime.setTextContent(currentXadesSigningTime());
    ssp.appendChild(signingTime);

    Element signingCertificate = doc.createElementNS(XADES_NS, "xades:SigningCertificate");
    ssp.appendChild(signingCertificate);

    Element certEl = doc.createElementNS(XADES_NS, "xades:Cert");
    signingCertificate.appendChild(certEl);

    Element certDigest = doc.createElementNS(XADES_NS, "xades:CertDigest");
    certEl.appendChild(certDigest);
    Element certDigestMethod = doc.createElementNS(DS_NS, "ds:DigestMethod");
    certDigestMethod.setAttribute("Algorithm", digestUrl);
    certDigest.appendChild(certDigestMethod);
    Element certDigestValue = doc.createElementNS(DS_NS, "ds:DigestValue");
    certDigestValue.setTextContent(certificateDigestBase64(signingCert, digestUrl));
    certDigest.appendChild(certDigestValue);

    Element issuerSerial = doc.createElementNS(XADES_NS, "xades:IssuerSerial");
    certEl.appendChild(issuerSerial);
    Element x509IssuerName = doc.createElementNS(DS_NS, "ds:X509IssuerName");
    x509IssuerName.setTextContent(
        signingCert.getIssuerX500Principal().getName(X500Principal.RFC2253));
    issuerSerial.appendChild(x509IssuerName);
    Element x509SerialNumber = doc.createElementNS(DS_NS, "ds:X509SerialNumber");
    x509SerialNumber.setTextContent(signingCert.getSerialNumber().toString());
    issuerSerial.appendChild(x509SerialNumber);
  }

  /**
   * Sertifikanın DER kodlamasını verilen XAdES digest algoritmasıyla hash'leyip Base64 döner.
   * SHA-256, SHA-384, SHA-512 ve SHA-1 destekli — {@link SignatureProfileResolver} sahada nadiren
   * de olsa SHA-512/SHA-1 seçebiliyor.
   */
  private static String certificateDigestBase64(X509Certificate cert, String digestUrl)
      throws Exception {
    String javaAlg;
    if (digestUrl == null) {
      javaAlg = "SHA-256";
    } else if (digestUrl.endsWith("sha512")) {
      javaAlg = "SHA-512";
    } else if (digestUrl.endsWith("sha384")) {
      javaAlg = "SHA-384";
    } else if (digestUrl.endsWith("sha1")) {
      javaAlg = "SHA-1";
    } else {
      javaAlg = "SHA-256";
    }
    MessageDigest md = MessageDigest.getInstance(javaAlg);
    byte[] digest = md.digest(cert.getEncoded());
    return Base64.getEncoder().encodeToString(digest);
  }

  /** Sistem saatinden XAdES uyumlu (millis hassasiyetinde, offset'li) SigningTime üretir. */
  private static String currentXadesSigningTime() {
    OffsetDateTime now = OffsetDateTime.now(ZoneId.systemDefault()).truncatedTo(ChronoUnit.MILLIS);
    return XADES_SIGNING_TIME_FORMAT.format(now);
  }

  /**
   * {@code <ds:Signature>} ALTINDA (descendant) ilk {@code <ds:SignatureValue>}'u döner. Standart
   * XAdES'te her signature'ın tam olarak bir tane vardır.
   */
  private static Element findChildSignatureValue(Element signatureEl) {
    NodeList all = signatureEl.getElementsByTagNameNS(DS_NS, "SignatureValue");
    if (all.getLength() == 0) return null;
    return (Element) all.item(0);
  }

  /**
   * {@code Signature/Object/QualifyingProperties/UnsignedProperties/UnsignedSignatureProperties}
   * yolunda eksik node'ları sırayla oluşturup en alttakini döner.
   */
  private static Element findOrCreateUnsignedSignatureProperties(
      Element signatureEl, Document doc) {
    Element qualifyingProps =
        (Element) singleDescendantNs(signatureEl, XADES_NS, "QualifyingProperties");
    if (qualifyingProps == null) {
      // Object/QualifyingProperties yoksa, mevcut bir Object'in altına koy
      // veya yeni bir Object oluştur.
      Element obj = (Element) firstChildLocal(signatureEl, DS_NS, "Object");
      if (obj == null) {
        obj = doc.createElementNS(DS_NS, "ds:Object");
        signatureEl.appendChild(obj);
      }
      qualifyingProps = doc.createElementNS(XADES_NS, "xades:QualifyingProperties");
      String sigId = signatureEl.getAttribute("Id");
      if (sigId == null || sigId.isEmpty()) {
        sigId = "MerselSig-" + UUID.randomUUID().toString().replaceAll("-", "").substring(0, 12);
        signatureEl.setAttribute("Id", sigId);
        signatureEl.setIdAttribute("Id", true);
      }
      qualifyingProps.setAttribute("Target", "#" + sigId);
      obj.appendChild(qualifyingProps);
    }

    Element unsignedProps =
        (Element) firstChildLocal(qualifyingProps, XADES_NS, "UnsignedProperties");
    if (unsignedProps == null) {
      unsignedProps = doc.createElementNS(XADES_NS, "xades:UnsignedProperties");
      qualifyingProps.appendChild(unsignedProps);
    }

    Element ussp =
        (Element) firstChildLocal(unsignedProps, XADES_NS, "UnsignedSignatureProperties");
    if (ussp == null) {
      ussp = doc.createElementNS(XADES_NS, "xades:UnsignedSignatureProperties");
      unsignedProps.appendChild(ussp);
    }
    return ussp;
  }

  private static Node singleDescendantNs(Element parent, String ns, String localName) {
    NodeList list = parent.getElementsByTagNameNS(ns, localName);
    if (list.getLength() == 0) return null;
    return list.item(0);
  }

  private static Node firstChildLocal(Element parent, String ns, String localName) {
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      Node n = children.item(i);
      if (n.getNodeType() != Node.ELEMENT_NODE) continue;
      String nNs = n.getNamespaceURI();
      String nLocal = n.getLocalName();
      if (nLocal == null) nLocal = n.getNodeName();
      if (ns.equals(nNs) && localName.equals(nLocal)) return n;
    }
    return null;
  }

  /* ================================================================== */
  /* DOM helpers                                                         */
  /* ================================================================== */

  private static Document parseXml(byte[] xmlBytes) {
    try {
      DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
      dbf.setNamespaceAware(true);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      DocumentBuilder builder = dbf.newDocumentBuilder();
      return builder.parse(new ByteArrayInputStream(xmlBytes));
    } catch (Exception e) {
      throw new SignatureOperationException("XML parse edilemedi: " + e.getMessage(), e);
    }
  }

  private static byte[] serialise(Document doc) {
    try {
      Transformer transformer = TransformerFactory.newInstance().newTransformer();
      transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
      transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      transformer.transform(new DOMSource(doc), new StreamResult(out));
      return out.toByteArray();
    } catch (Exception e) {
      throw new SignatureOperationException("XML serileştirilemedi: " + e.getMessage(), e);
    }
  }

  /* ================================================================== */
  /* Base64 line-wrap normalisation                                      */
  /* ================================================================== */

  /**
   * Standart XAdES Base64 satır genişliği: 76 karakter (RFC 2045 / MIME default; Apache Santuario,
   * OpenSSL, eu.europa.esig DSS hepsi aynı genişlikte üretir). Sahada üretilen imzaların görsel
   * kimliği ile uyumlu olsun.
   */
  private static final int BASE64_LINE_WIDTH = 76;

  /**
   * Verilen subtree içindeki {@code <ds:X509Certificate>} ve {@code <ds:SignatureValue>}
   * elementlerinin Base64 text içeriğini standart 76 karakter LF wrap'ine normalize eder.
   *
   * <h3>Neden gerekli?</h3>
   *
   * <p>Apache Santuario, {@code <ds:X509Certificate>} ve {@code <ds:SignatureValue>} text
   * node'larını {@code Base64.encodeToString} (Apache Commons MIME mode) ile yazar; çıktı 76
   * karakterde {@code \r\n} ile kırılır. DOM Transformer XML 1.0 spec gereği literal {@code \r}
   * karakterini text içeriğinde {@code &#13;} entity'si olarak escape eder (round-trip korunsun
   * diye), sonuçta agent'ın ürettiği XAdES dosyası standart araçlarla üretilenlerden görsel olarak
   * farklı çıkıyordu (her satır sonu {@code &#13;} taşıyordu).
   *
   * <h3>Neden global property ile değil node-bazlı?</h3>
   *
   * <p>{@code -Dorg.apache.xml.security.ignoreLineBreaks=true} sistem property'si Santuario sınıfı
   * yüklenmeden ÖNCE set edilmek zorunda; agent başlatılırken Spring autoconfigure Santuario'yu
   * zaten yüklemiş oluyor. Bu node-bazlı normalize global yan etki yaratmadan aynı sonucu veriyor.
   *
   * <h3>İmza geçerliliği etkilenir mi?</h3>
   *
   * <p>Hayır. {@code <ds:X509Certificate>} ve {@code <ds:SignatureValue>} text node'ları
   * <b>canonicalization / digest girişi değil</b>; yalnız Base64 decode edilip ham byte'lara
   * çevriliyor. Base64 decoder whitespace'i (space/tab/CR/LF) zaten yok sayar. Aynı yaklaşım server
   * projesinde {@code TestUserCounterSignatureService#rewrapBase64InSubtree} tarafından
   * kullanılıyor (kardeş regresyon testi: {@code TestUserCounterSignatureCleanOutputTest}).
   *
   * <p>Diğer Base64 taşıyan ama digest girişi olabilen elementler ({@code DigestValue}, {@code
   * CertDigest > DigestValue}) bu normalize'in dışında bırakılır; onlar bizim tarafımızdan zaten
   * tek satır olarak yazılıyor (JDK {@code Base64.getEncoder()} default line-break üretmez),
   * dokunmaya gerek yok.
   */
  static void rewrapBase64InSignatureSubtree(Element root) {
    if (root == null) {
      return;
    }
    rewrapBase64ForAll(root, DS_NS, "X509Certificate");
    rewrapBase64ForAll(root, DS_NS, "SignatureValue");
  }

  private static void rewrapBase64ForAll(Element root, String ns, String localName) {
    NodeList list = root.getElementsByTagNameNS(ns, localName);
    for (int i = 0; i < list.getLength(); i++) {
      Element el = (Element) list.item(i);
      String text = el.getTextContent();
      if (text == null || text.isEmpty()) {
        continue;
      }
      // Önce mevcut whitespace'leri (Santuario CRLF, Transformer indentation) sıyır → ham
      // Base64. Sonra standart LF wrap ile yeniden böl.
      String raw = text.replaceAll("[\\r\\n\\t ]+", "");
      if (raw.isEmpty()) {
        continue;
      }
      String wrapped = wrapBase64(raw);
      if (!wrapped.equals(text)) {
        el.setTextContent(wrapped);
      }
    }
  }

  /**
   * Base64 string'ini {@link #BASE64_LINE_WIDTH} karakter genişliğinde LF ile böler. Standalone,
   * kütüphane bağımlılığı yok — JDK MIME encoder'ı line separator olarak {@code \r\n} kullanır
   * (XML'de aynı problem); JDK basic encoder hiç wrap yapmaz (tek-satır görsel kirlilik).
   */
  static String wrapBase64(String base64) {
    int len = base64.length();
    if (len <= BASE64_LINE_WIDTH) {
      return base64;
    }
    StringBuilder sb = new StringBuilder(len + len / BASE64_LINE_WIDTH + 1);
    int offset = 0;
    while (offset < len) {
      int end = Math.min(offset + BASE64_LINE_WIDTH, len);
      sb.append(base64, offset, end);
      if (end < len) {
        sb.append('\n');
      }
      offset = end;
    }
    return sb.toString();
  }

  /**
   * İmzalama akışı başlamadan önce toplanabilecek tanılama bağlamını üretir: terminal adı, ATR,
   * algılanan kart tipi, çözülen lib yolu. Resolver bu yapıyı zenginleştirerek (token info,
   * mekanizma listesi, fallback stratejisi) hata yanıtına ekler.
   */
  SignatureDiagnostics baseDiagnosticsFor(SignDocumentDto dto, Path libraryPath) {
    SignatureDiagnostics diag = new SignatureDiagnostics();
    if (dto != null) {
      diag.setTerminalName(dto.getTerminalName());
    }
    if (libraryPath != null) {
      diag.setPkcs11Library(libraryPath.toString());
    }
    if (readerService != null && dto != null && dto.getTerminalName() != null) {
      try {
        SmartCardInfo info = readerService.findByTerminalName(dto.getTerminalName());
        if (info != null) {
          diag.setAtr(info.getAtrHex());
          if (info.getCardType() != null) {
            diag.setCardType(info.getCardType().getName());
          }
        }
      } catch (RuntimeException scanFail) {
        // Tanılama best-effort; readerService çökerse imzalama yine devam etsin.
        log.debug("Tanılama bağlamı için kart bilgisi alınamadı: {}", scanFail.getMessage());
      }
    }
    return diag;
  }

  /**
   * Cause zincirinde "Unsupported parameters" / "CKR_MECHANISM_INVALID" / "Mechanism not supported"
   * gibi bilinen algoritma uyumsuzluğu pattern'lerini ararsa {@code
   * SIGNATURE_ALGORITHM_UNSUPPORTED} kodunu üretir; aksi halde generic {@code SIGNATURE_FAILED}.
   * Frontend bu kod farkıyla "kart firmware'i güncelleme önerisi" gösterebilir.
   */
  static String classifySignatureFailure(Throwable e) {
    if (e == null) return SignatureOperationException.CODE_FAILED;
    String[] needles = {
      "unsupported parameters",
      "ckr_mechanism_invalid",
      "ckr_key_type_inconsistent",
      "ckr_function_not_supported",
      "mechanism not supported",
      "no such algorithm",
      "unsupportedalgorithm"
    };
    for (String n : needles) {
      if (CauseChainExtractor.findContaining(e, n) != null) {
        return SignatureOperationException.CODE_ALGORITHM_UNSUPPORTED;
      }
    }
    return SignatureOperationException.CODE_FAILED;
  }

  private static byte[] readBytes(SignDocumentDto dto) {
    if (dto == null || dto.getContent() == null) {
      throw new IllegalArgumentException("İmzalanacak içerik boş.");
    }
    try {
      byte[] bytes = dto.getContent().getBytes();
      if (bytes == null || bytes.length == 0) {
        throw new IllegalArgumentException("İmzalanacak XML boş.");
      }
      return bytes;
    } catch (java.io.IOException e) {
      throw new SignatureOperationException("Yüklenen XML okunamadı: " + e.getMessage(), e);
    }
  }
}
