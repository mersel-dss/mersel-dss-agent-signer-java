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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import org.xipki.pkcs11.wrapper.PKCS11Exception;

import io.mersel.dss.agent.api.dtos.SignDocumentDto;
import io.mersel.dss.agent.api.exceptions.Pkcs11AuthException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;
import io.mersel.dss.agent.api.exceptions.SignatureOperationException;
import io.mersel.dss.agent.api.exceptions.SignerException;
import io.mersel.dss.agent.api.models.SignatureDiagnostics;
import io.mersel.dss.agent.api.services.certificate.CertificateChainBuilder;
import io.mersel.dss.agent.api.services.keystore.Pkcs11Errors;
import io.mersel.dss.agent.api.services.smartcard.SmartCardManager;
import io.mersel.dss.agent.api.services.smartcard.SmartCardReaderService;

/**
 * {@link XadesService} fiziksel kart dispatch'i: XAdES-BES ve counter-signature tek yoldan (IAIK
 * native) geçer ve {@link io.mersel.dss.agent.api.services.keystore.IaikPkcs11Signer#execute}
 * altında çalışır — oturum kaybı şeffaf biçimde tekrar denenir, PIN hatası tekrar denenmez.
 *
 * <p>Kart olmadan test için {@code doXadesBesSignNative} / {@code doCounterSignatureNative} Mockito
 * spy ile override edilir; çağrı sayıları doğrulanır.
 */
class XadesServiceDispatchTest {

  private static final String CERT_ID = "a2c3dfb6572a06";
  private static final long CKR_SESSION_HANDLE_INVALID = 0xB3L;
  private static final long CKR_PIN_INCORRECT = 0xA0L;

  private SignDocumentDto dto() {
    SignDocumentDto dto = new SignDocumentDto();
    MultipartFile file =
        new MockMultipartFile(
            "content", "doc.xml", "text/xml", "<r/>".getBytes(StandardCharsets.UTF_8));
    dto.setContent(file);
    dto.setTerminalName("Feitian SCR301");
    dto.setPin("1234");
    dto.setCertificateId(CERT_ID);
    return dto;
  }

  private XadesService newSpyService(Path libPath) {
    SmartCardManager cm = Mockito.mock(SmartCardManager.class);
    Mockito.when(cm.resolveLibrary(Mockito.anyString(), Mockito.any())).thenReturn(libPath);
    Mockito.when(cm.resolveLibrary(Mockito.anyString(), Mockito.isNull())).thenReturn(libPath);
    CertificateChainBuilder cb = Mockito.mock(CertificateChainBuilder.class);
    SmartCardReaderService rs = Mockito.mock(SmartCardReaderService.class);
    return Mockito.spy(
        new XadesService(
            cm, cb, rs, new io.mersel.dss.agent.api.services.virtualtoken.VirtualTokenRegistry()));
  }

  private static Path lib(String name) {
    return Paths.get("/nonexistent/dispatch-test/" + name + "/libakisp11.dylib");
  }

  private static RuntimeException sessionLoss() {
    return Pkcs11Errors.toException(new PKCS11Exception(CKR_SESSION_HANDLE_INVALID), "C_Sign");
  }

  private static byte[] nativeSign(XadesService svc, Path libPath) throws Exception {
    return svc.doXadesBesSignNative(
        Mockito.any(byte[].class),
        Mockito.eq(libPath),
        Mockito.eq(CERT_ID),
        Mockito.eq("1234"),
        Mockito.any(SignatureDiagnostics.class));
  }

  private static byte[] nativeCounterSign(XadesService svc, Path libPath) throws Exception {
    return svc.doCounterSignatureNative(
        Mockito.any(byte[].class),
        Mockito.eq(libPath),
        Mockito.eq(CERT_ID),
        Mockito.eq("1234"),
        Mockito.any(SignatureDiagnostics.class));
  }

  @Test
  void physicalCard_signsThroughNativePathOnce() throws Exception {
    Path libPath = lib("ok");
    XadesService svc = newSpyService(libPath);
    byte[] out = "<r><Signature/></r>".getBytes(StandardCharsets.UTF_8);
    nativeSign(Mockito.doReturn(out).when(svc), libPath);

    assertThat(svc.signXmlDocument(dto())).isEqualTo(out);

    nativeSign(Mockito.verify(svc, Mockito.times(1)), libPath);
  }

  @Test
  void sessionLossDuringSign_isRetriedTransparently() throws Exception {
    Path libPath = lib("retry");
    XadesService svc = newSpyService(libPath);
    byte[] out = "<r><Signature/></r>".getBytes(StandardCharsets.UTF_8);
    nativeSign(Mockito.doThrow(sessionLoss()).doReturn(out).when(svc), libPath);

    assertThat(svc.signXmlDocument(dto())).isEqualTo(out);

    nativeSign(Mockito.verify(svc, Mockito.times(2)), libPath);
  }

  @Test
  void persistentSessionLoss_surfacesSessionLostWithDiagnostics() throws Exception {
    Path libPath = lib("lost");
    XadesService svc = newSpyService(libPath);
    nativeSign(Mockito.doThrow(sessionLoss()).when(svc), libPath);

    assertThatThrownBy(() -> svc.signXmlDocument(dto()))
        .isInstanceOf(Pkcs11LibraryException.class)
        .satisfies(
            e -> {
              Pkcs11LibraryException ple = (Pkcs11LibraryException) e;
              assertThat(ple.getErrorCode()).isEqualTo(Pkcs11Errors.SESSION_LOST_CODE);
              assertThat(ple.getDiagnostics()).isNotNull();
            });

    nativeSign(Mockito.verify(svc, Mockito.times(3)), libPath);
  }

  @Test
  void pinError_passesThroughWithoutRetry() throws Exception {
    Path libPath = lib("pin");
    XadesService svc = newSpyService(libPath);
    RuntimeException pin =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_PIN_INCORRECT), "C_Login");
    nativeSign(Mockito.doThrow(pin).when(svc), libPath);

    assertThatThrownBy(() -> svc.signXmlDocument(dto()))
        .isSameAs(pin)
        .isInstanceOf(Pkcs11AuthException.class);
    assertThat(((SignerException) pin).getDiagnostics()).isNotNull();

    nativeSign(Mockito.verify(svc, Mockito.times(1)), libPath);
  }

  @Test
  void unrelatedFailure_isWrappedAsSignatureOperationException() throws Exception {
    Path libPath = lib("other");
    XadesService svc = newSpyService(libPath);
    nativeSign(Mockito.doThrow(new IllegalStateException("canonicalization")).when(svc), libPath);

    assertThatThrownBy(() -> svc.signXmlDocument(dto()))
        .isInstanceOf(SignatureOperationException.class)
        .hasMessageContaining("canonicalization");

    nativeSign(Mockito.verify(svc, Mockito.times(1)), libPath);
  }

  @Test
  void counterSignature_usesNativePathAndRecoversFromSessionLoss() throws Exception {
    Path libPath = lib("counter");
    XadesService svc = newSpyService(libPath);
    byte[] out = "<doc><Signature/></doc>".getBytes(StandardCharsets.UTF_8);
    nativeCounterSign(Mockito.doThrow(sessionLoss()).doReturn(out).when(svc), libPath);

    assertThat(svc.signHrXmlCounterSignature(dto())).isEqualTo(out);

    nativeCounterSign(Mockito.verify(svc, Mockito.times(2)), libPath);
  }

  @Test
  void counterSignature_unrelatedFailureIsWrapped() throws Exception {
    Path libPath = lib("counter-other");
    XadesService svc = newSpyService(libPath);
    nativeCounterSign(Mockito.doThrow(new IllegalStateException("xpath")).when(svc), libPath);

    assertThatThrownBy(() -> svc.signHrXmlCounterSignature(dto()))
        .isInstanceOf(SignatureOperationException.class)
        .hasMessageContaining("xpath");

    nativeCounterSign(Mockito.verify(svc, Mockito.times(1)), libPath);
  }
}
