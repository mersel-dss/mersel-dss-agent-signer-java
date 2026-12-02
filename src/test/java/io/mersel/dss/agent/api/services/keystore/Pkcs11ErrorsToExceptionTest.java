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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.security.GeneralSecurityException;

import org.junit.jupiter.api.Test;
import org.xipki.pkcs11.wrapper.PKCS11Exception;

import io.mersel.dss.agent.api.exceptions.Pkcs11AuthException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;
import io.mersel.dss.agent.api.exceptions.SignatureOperationException;

/**
 * {@link Pkcs11Errors#toException}, {@link Pkcs11Errors#isSessionLoss} ve {@link
 * Pkcs11Errors#sessionLost}: IAIK (xipki) {@link PKCS11Exception} → HTTP katmanının anladığı
 * yapısal exception eşlemesi ve oturum kaybı tespiti.
 */
class Pkcs11ErrorsToExceptionTest {

  private static final long CKR_DEVICE_ERROR = 0x30L;
  private static final long CKR_SESSION_CLOSED = 0xB0L;
  private static final long CKR_SESSION_COUNT = 0xB1L;
  private static final long CKR_SESSION_HANDLE_INVALID = 0xB3L;
  private static final long CKR_PIN_INCORRECT = 0xA0L;
  private static final long CKR_PIN_LOCKED = 0xA4L;
  private static final long CKR_TOKEN_NOT_PRESENT = 0xE0L;
  private static final long CKR_USER_NOT_LOGGED_IN = 0x101L;
  private static final long CKR_CRYPTOKI_NOT_INITIALIZED = 0x190L;

  @Test
  void wrongPin_mapsToAuthExceptionWithStructuredFields() {
    PKCS11Exception cause = new PKCS11Exception(CKR_PIN_INCORRECT);

    RuntimeException mapped = Pkcs11Errors.toException(cause, "C_Login");

    assertThat(mapped).isInstanceOf(Pkcs11AuthException.class);
    Pkcs11AuthException auth = (Pkcs11AuthException) mapped;
    assertThat(auth.getErrorCode()).isEqualTo("PKCS11_PIN_INCORRECT");
    assertThat(auth.getPkcs11Code()).isEqualTo("CKR_PIN_INCORRECT");
    assertThat(auth.isLocked()).isFalse();
    assertThat(auth.getCause()).isSameAs(cause);
  }

  @Test
  void lockedPin_setsLockedAndZeroAttempts() {
    RuntimeException mapped =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_PIN_LOCKED), "C_Login");

    Pkcs11AuthException auth = (Pkcs11AuthException) mapped;
    assertThat(auth.getErrorCode()).isEqualTo("PKCS11_PIN_LOCKED");
    assertThat(auth.isLocked()).isTrue();
    assertThat(auth.getAttemptsRemainingHint()).isEqualTo("0");
  }

  @Test
  void tokenRemoved_isLibraryErrorNotAuth() {
    RuntimeException mapped =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_TOKEN_NOT_PRESENT), "C_OpenSession");

    assertThat(mapped).isInstanceOf(Pkcs11LibraryException.class);
    assertThat(mapped.getMessage()).contains("CKR_TOKEN_NOT_PRESENT");
  }

  @Test
  void sessionHandleInvalid_mapsToSessionLostCode() {
    PKCS11Exception cause = new PKCS11Exception(CKR_SESSION_HANDLE_INVALID);

    RuntimeException mapped = Pkcs11Errors.toException(cause, "C_Sign");

    assertThat(mapped).isInstanceOf(Pkcs11LibraryException.class);
    assertThat(((Pkcs11LibraryException) mapped).getErrorCode())
        .isEqualTo(Pkcs11Errors.SESSION_LOST_CODE);
    assertThat(mapped.getMessage()).contains("C_Sign").contains("CKR_SESSION_HANDLE_INVALID");
    assertThat(mapped.getCause()).isSameAs(cause);
    // Sarılmış hali de execute() tarafından oturum kaybı olarak tanınmalı.
    assertThat(Pkcs11Errors.isSessionLoss(mapped)).isTrue();
  }

  @Test
  void sessionCount_mapsToSessionLimitCode() {
    RuntimeException mapped =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_SESSION_COUNT), "C_OpenSession");

    assertThat(((Pkcs11LibraryException) mapped).getErrorCode())
        .isEqualTo(Pkcs11Errors.SESSION_LIMIT_CODE);
    assertThat(Pkcs11Errors.isSessionLoss(mapped)).isFalse();
  }

  @Test
  void unknownCkr_keepsOperationAndCodeInMessage() {
    RuntimeException mapped =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_DEVICE_ERROR + 0x80000000L), "C_Sign");

    assertThat(mapped).isInstanceOf(Pkcs11LibraryException.class);
    assertThat(mapped.getMessage()).startsWith("C_Sign başarısız");
  }

  @Test
  void nonPkcs11Cause_fallsBackToLibraryException() {
    RuntimeException mapped = Pkcs11Errors.toException(new IOException("disk error"), "C_Login");

    assertThat(mapped).isInstanceOf(Pkcs11LibraryException.class);
    assertThat(mapped.getMessage()).contains("disk error");
  }

  @Test
  void isSessionLoss_recognisesAllRecoverableCodes() {
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_SESSION_HANDLE_INVALID)))
        .isTrue();
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_SESSION_CLOSED))).isTrue();
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_USER_NOT_LOGGED_IN))).isTrue();
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_CRYPTOKI_NOT_INITIALIZED)))
        .isTrue();
  }

  @Test
  void isSessionLoss_neverTrueForPinOrUnrelatedErrors() {
    // PIN hatası tekrar denenirse kartın kilit sayacı boşa harcanır.
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_PIN_INCORRECT))).isFalse();
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_PIN_LOCKED))).isFalse();
    assertThat(Pkcs11Errors.isSessionLoss(new PKCS11Exception(CKR_DEVICE_ERROR))).isFalse();
    assertThat(Pkcs11Errors.isSessionLoss(new IOException("x"))).isFalse();
    assertThat(Pkcs11Errors.isSessionLoss(null)).isFalse();
  }

  @Test
  void isSessionLoss_findsCodeBehindSignatureLayers() {
    // PAdES yolu: iText → GeneralSecurityException → SignatureOperationException → kart hatası.
    Throwable card =
        Pkcs11Errors.toException(new PKCS11Exception(CKR_SESSION_HANDLE_INVALID), "C_Sign");
    Throwable wrapped =
        new SignatureOperationException(
            "PAdES imzalama başarısız", new GeneralSecurityException("CMS", card));

    assertThat(Pkcs11Errors.isSessionLoss(wrapped)).isTrue();
  }

  @Test
  void sessionLost_isActionableAndKeepsCause() {
    PKCS11Exception last = new PKCS11Exception(CKR_SESSION_HANDLE_INVALID);

    Pkcs11LibraryException ex = Pkcs11Errors.sessionLost("xades-imza", last);

    assertThat(ex.getErrorCode()).isEqualTo("PKCS11_SESSION_LOST");
    assertThat(ex.getMessage())
        .contains("CKR_SESSION_HANDLE_INVALID")
        .contains("xades-imza")
        .contains("çıkarıp takın");
    assertThat(ex.getCause()).isSameAs(last);
  }
}
