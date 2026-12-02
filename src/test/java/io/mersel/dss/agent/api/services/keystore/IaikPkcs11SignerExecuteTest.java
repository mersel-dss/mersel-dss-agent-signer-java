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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.xipki.pkcs11.wrapper.PKCS11Exception;

import io.mersel.dss.agent.api.exceptions.Pkcs11AuthException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;

/**
 * {@link IaikPkcs11Signer#execute}: kütüphane kilidi + oturum kaybı kurtarması. Gerçek PKCS#11
 * modülüne dokunmaz — iş birimi sahte; modül cache'inde kayıt olmadığı için sürücü reset adımı
 * no-op'tur.
 */
class IaikPkcs11SignerExecuteTest {

  private static final long CKR_SESSION_HANDLE_INVALID = 0xB3L;
  private static final long CKR_PIN_INCORRECT = 0xA0L;

  private static Path fakeLib(String name) {
    return Paths.get("/nonexistent/execute-test/" + name + "/libfake.so");
  }

  private static RuntimeException sessionLoss() {
    return Pkcs11Errors.toException(new PKCS11Exception(CKR_SESSION_HANDLE_INVALID), "C_Sign");
  }

  @Test
  void sessionLoss_isRetriedWithFreshAttemptAndRecovers() {
    AtomicInteger runs = new AtomicInteger();
    Object before = IaikPkcs11Signer.diagnosticsSnapshot().get("sessionLossRecovered");

    String result =
        IaikPkcs11Signer.execute(
            fakeLib("recover"),
            "test",
            () -> {
              if (runs.incrementAndGet() == 1) {
                throw sessionLoss();
              }
              return "ok";
            });

    assertThat(result).isEqualTo("ok");
    assertThat(runs.get()).isEqualTo(2);
    assertThat((Long) IaikPkcs11Signer.diagnosticsSnapshot().get("sessionLossRecovered"))
        .isGreaterThan((Long) before);
  }

  @Test
  void sessionLossBehindCheckedSignatureException_isAlsoRetried() throws Exception {
    // PAdES: kart hatası iText/BC katmanlarında GeneralSecurityException içine sarılır.
    AtomicInteger runs = new AtomicInteger();

    String result =
        IaikPkcs11Signer.execute(
            fakeLib("wrapped"),
            "test",
            () -> {
              if (runs.incrementAndGet() == 1) {
                throw new GeneralSecurityException("CMS", sessionLoss());
              }
              return "ok";
            });

    assertThat(result).isEqualTo("ok");
    assertThat(runs.get()).isEqualTo(2);
  }

  @Test
  void persistentSessionLoss_givesUpAfterThreeAttemptsWithSessionLostCode() {
    AtomicInteger runs = new AtomicInteger();

    assertThatThrownBy(
            () ->
                IaikPkcs11Signer.execute(
                    fakeLib("exhaust"),
                    "xades-imza",
                    () -> {
                      runs.incrementAndGet();
                      throw sessionLoss();
                    }))
        .isInstanceOf(Pkcs11LibraryException.class)
        .satisfies(
            e -> {
              Pkcs11LibraryException ple = (Pkcs11LibraryException) e;
              assertThat(ple.getErrorCode()).isEqualTo(Pkcs11Errors.SESSION_LOST_CODE);
              assertThat(ple.getMessage()).contains("xades-imza");
              assertThat(Pkcs11Errors.isSessionLoss(ple)).isTrue();
            });
    assertThat(runs.get()).isEqualTo(3);
  }

  @Test
  void pinError_isNeverRetried() {
    AtomicInteger runs = new AtomicInteger();

    assertThatThrownBy(
            () ->
                IaikPkcs11Signer.execute(
                    fakeLib("pin"),
                    "test",
                    () -> {
                      runs.incrementAndGet();
                      throw Pkcs11Errors.toException(
                          new PKCS11Exception(CKR_PIN_INCORRECT), "C_Login");
                    }))
        .isInstanceOf(Pkcs11AuthException.class);
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  void unrelatedError_propagatesUnchangedWithoutRetry() {
    AtomicInteger runs = new AtomicInteger();
    IllegalStateException boom = new IllegalStateException("boom");

    assertThatThrownBy(
            () ->
                IaikPkcs11Signer.execute(
                    fakeLib("other"),
                    "test",
                    () -> {
                      runs.incrementAndGet();
                      throw boom;
                    }))
        .isSameAs(boom);
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  void nestedExecute_doesNotRetryInside_outerRecovers() throws Exception {
    Path lib = fakeLib("nested");
    AtomicInteger innerRuns = new AtomicInteger();
    AtomicInteger outerRuns = new AtomicInteger();

    String result =
        IaikPkcs11Signer.execute(
            lib,
            "outer",
            () -> {
              outerRuns.incrementAndGet();
              return IaikPkcs11Signer.execute(
                  lib,
                  "inner",
                  () -> {
                    if (innerRuns.incrementAndGet() == 1) {
                      throw sessionLoss();
                    }
                    return "ok";
                  });
            });

    assertThat(result).isEqualTo("ok");
    // İç çağrı kendi başına tekrar denemez; kurtarmayı dış execute üstlenir.
    assertThat(innerRuns.get()).isEqualTo(2);
    assertThat(outerRuns.get()).isEqualTo(2);
  }

  @Test
  void sameLibrary_isSerialised_neverTwoOperationsAtOnce() throws Exception {
    Path lib = fakeLib("serial");
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    int threads = 6;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final int n = i;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return IaikPkcs11Signer.execute(
                      lib,
                      "concurrent",
                      () -> {
                        int now = active.incrementAndGet();
                        maxActive.accumulateAndGet(now, Math::max);
                        Thread.sleep(20);
                        active.decrementAndGet();
                        return n;
                      });
                }));
      }
      start.countDown();
      for (Future<Integer> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(maxActive.get()).isEqualTo(1);
  }

  @Test
  void differentLibraries_doNotBlockEachOther() throws Exception {
    CountDownLatch insideA = new CountDownLatch(1);
    CountDownLatch releaseA = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<String> a =
          pool.submit(
              () ->
                  IaikPkcs11Signer.execute(
                      fakeLib("lib-a"),
                      "a",
                      () -> {
                        insideA.countDown();
                        releaseA.await(10, TimeUnit.SECONDS);
                        return "a";
                      }));
      assertThat(insideA.await(10, TimeUnit.SECONDS)).isTrue();

      // A kendi kilidini tutarken B kütüphanesi beklemeden çalışabilmeli.
      String b = IaikPkcs11Signer.execute(fakeLib("lib-b"), "b", () -> "b");

      assertThat(b).isEqualTo("b");
      releaseA.countDown();
      assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo("a");
    } finally {
      pool.shutdownNow();
    }
  }
}
