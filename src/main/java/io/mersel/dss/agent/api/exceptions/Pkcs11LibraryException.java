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
package io.mersel.dss.agent.api.exceptions;

/**
 * PKCS#11 paylaşımlı kütüphane (DLL/SO/DYLIB) yüklenemedi / initialize edilemedi ya da kartla
 * PKCS#11 oturumu kurulamadı / sürdürülemedi. HTTP 503.
 */
public class Pkcs11LibraryException extends SignerException {
  private static final long serialVersionUID = 1L;

  public Pkcs11LibraryException(String message) {
    super("PKCS11_UNAVAILABLE", message);
  }

  public Pkcs11LibraryException(String message, Throwable cause) {
    super("PKCS11_UNAVAILABLE", message, cause);
  }

  /**
   * {@code PKCS11_UNAVAILABLE} yerine daha özel bir 503 kodu (ör. {@code PKCS11_SESSION_LOST},
   * {@code PKCS11_CARD_BUSY}) taşımak için.
   */
  public Pkcs11LibraryException(String errorCode, String message, Throwable cause) {
    super(errorCode, message, cause);
  }
}
