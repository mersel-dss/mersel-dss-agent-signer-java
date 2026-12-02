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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;
import io.mersel.dss.agent.api.exceptions.SmartCardException;

/**
 * PKCS#11 token üzerindeki <b>public</b> X.509 sertifikalarını <b>PIN'siz</b> okur.
 *
 * <p>PKCS#11 v2.40 §10.4 gereği {@code CKO_CERTIFICATE} objeleri {@code CKA_PRIVATE=FALSE} ile
 * saklanır ve login olmadan okunabilir. Okuma {@link IaikPkcs11Signer#openPublic} ile açılan
 * salt-okunur oturumda yapılır; her slot için oturum açılır, okunur ve kapatılır (kartta açık
 * oturum kalmaz):
 *
 * <pre>
 *   C_OpenSession(slot, CKF_SERIAL_SESSION)                // public R/O session, login YOK
 *     C_FindObjectsInit / C_FindObjects / C_FindObjectsFinal  (CKO_CERTIFICATE + CKC_X_509)
 *     C_GetAttributeValue(handle, {CKA_LABEL, CKA_ID, CKA_VALUE})
 *   C_CloseSession
 * </pre>
 *
 * <p>Alias çözümü: önce {@code CKA_LABEL} (UTF-8 string), yoksa {@code CKA_ID} hex-encode, o da
 * yoksa {@code "cert-<handleHex>"} fallback'i. İmza akışı ({@link IaikPkcs11Signer#findSigningKey})
 * aynı alias'larla eşleşir.
 */
public final class Pkcs11PublicCertificateReader {

  private static final Logger log = LoggerFactory.getLogger(Pkcs11PublicCertificateReader.class);

  private Pkcs11PublicCertificateReader() {
    /* static-only */
  }

  /**
   * Verilen PKCS#11 kütüphanesinin tüm token'larındaki X.509 sertifikalarını okur. Token yoksa boş
   * liste döner. Slot bazlı hatalar (bozuk token, removed card) yutulur — geri kalan slot'lar
   * denenir.
   *
   * @throws Pkcs11LibraryException kütüphane initialize edilemediğinde
   */
  public static List<TokenCertificate> read(Path libraryPath) {
    return read(libraryPath, OptionalLong.empty());
  }

  /**
   * {@link #read(Path)} ile aynı; ek olarak {@code onlySlotId} verilirse <b>yalnız o slot'taki</b>
   * sertifikaları okur. Aynı anda birden çok kart takılıyken (örn. bir okuyucuda NES Bulut, bir
   * başkasında Mali Mühür) seçilen okuyucunun kartı dışındaki sertifikaların listeye sızmasını
   * engeller.
   *
   * <p>{@code onlySlotId} boşsa veya verilen slotID listede yoksa <b>tüm</b> token-present slot'lar
   * okunur — kullanıcının kartını yanlışlıkla gizlememek için güvenli fallback. Çağıran taraf slot
   * eşlemesini {@link IaikPkcs11Signer#matchSlotIdByTerminal} ile çözer.
   *
   * <p>Oturum kaybında ({@code CKR_SESSION_HANDLE_INVALID} vb.) okuma {@link
   * IaikPkcs11Signer#execute} tarafından otomatik olarak tekrarlanır.
   */
  public static List<TokenCertificate> read(final Path libraryPath, final OptionalLong onlySlotId) {
    if (libraryPath == null) {
      throw new IllegalArgumentException("libraryPath null olamaz.");
    }
    final OptionalLong scopeRequest = onlySlotId == null ? OptionalLong.empty() : onlySlotId;
    return IaikPkcs11Signer.execute(
        libraryPath, "sertifika-listeleme", () -> readOnce(libraryPath, scopeRequest));
  }

  private static List<TokenCertificate> readOnce(Path libraryPath, OptionalLong onlySlotId) {
    long[] slotList = IaikPkcs11Signer.tokenPresentSlotIds(libraryPath);
    if (slotList.length == 0) {
      log.warn("PKCS#11 slot'unda token yok: {}", libraryPath);
      return new ArrayList<TokenCertificate>();
    }

    // İstenen slot listede yoksa fallback olarak tüm slotları okuyacağız (kartı gizleme).
    boolean scope = onlySlotId.isPresent() && contains(slotList, onlySlotId.getAsLong());
    if (onlySlotId.isPresent() && !scope) {
      log.debug(
          "İstenen slotID={} token-present listede yok; tüm slotlar okunacak (lib={}).",
          onlySlotId.getAsLong(),
          libraryPath);
    }

    List<TokenCertificate> result = new ArrayList<TokenCertificate>();
    for (long slotID : slotList) {
      if (scope && slotID != onlySlotId.getAsLong()) {
        continue; // seçilen okuyucu/slot dışındaki kartları atla
      }
      try (IaikPkcs11Signer card = IaikPkcs11Signer.openPublic(libraryPath, slotID)) {
        result.addAll(card.readCertificates());
      } catch (SmartCardException | Pkcs11LibraryException e) {
        if (Pkcs11Errors.isSessionLoss(e)) {
          throw e; // execute() taze oturumla tekrar dener
        }
        log.warn("Slot okuma hatası (slot={}, lib={}): {}", slotID, libraryPath, e.getMessage());
      }
    }
    return result;
  }

  private static boolean contains(long[] arr, long v) {
    for (long x : arr) {
      if (x == v) {
        return true;
      }
    }
    return false;
  }
}
