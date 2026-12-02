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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xipki.pkcs11.wrapper.MechanismInfo;

import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;

/**
 * Bir PKCS#11 token'ının desteklediği {@code CKM_*} mekanizma listesini ve token meta bilgilerini
 * <b>PIN'siz</b> okur.
 *
 * <p>"Bazı kartlarda imzalama çalışıyor, bazılarında 'Unsupported parameters' hatası alıyoruz"
 * sorusunun cevabını veren araç. AKIS / SafeSign / Gemalto firmware revizyonları farklı mekanizma
 * setleri açar; {@code SignatureProfileResolver} ve tanılama ekranı hangi mekanizmanın olup
 * olmadığını buradan görür.
 *
 * <h2>PIN gerektirmez</h2>
 *
 * PKCS#11 spec §10.4: {@code C_GetMechanismList}, {@code C_GetMechanismInfo} ve {@code
 * C_GetTokenInfo} login öncesi çağrılabilir. {@link IaikPkcs11Signer#openPublic} salt-okunur
 * oturumu kullanılır ve okuma sonrası kapatılır — token sayacı harcanmaz, kartta oturum kalmaz.
 */
public final class Pkcs11MechanismProbe {

  private static final Logger log = LoggerFactory.getLogger(Pkcs11MechanismProbe.class);

  private Pkcs11MechanismProbe() {
    /* static-only */
  }

  /**
   * Verilen PKCS#11 lib'inin <b>ilk</b> token bulunan slot'undan mekanizma listesini ve token
   * info'yu okur. Hiç token yoksa {@link ProbeResult#empty(Path)} döner.
   *
   * @throws Pkcs11LibraryException kütüphane yüklenemez veya {@code C_GetSlotList} başarısızsa
   */
  public static ProbeResult probe(final Path libraryPath) {
    if (libraryPath == null) {
      throw new IllegalArgumentException("libraryPath null olamaz.");
    }
    return IaikPkcs11Signer.execute(
        libraryPath,
        "mekanizma-keşfi",
        () -> {
          long[] slotList = IaikPkcs11Signer.tokenPresentSlotIds(libraryPath);
          if (slotList.length == 0) {
            log.debug("Mekanizma probe: slot/token yok ({}).", libraryPath);
            return ProbeResult.empty(libraryPath);
          }
          return probeSlotOnce(libraryPath, slotList[0]);
        });
  }

  /**
   * Belirli bir slot için mekanizma listesini okur. {@link #probe(Path)} default olarak ilk slot'u
   * kullanır; multi-slot senaryosunda doğrudan slot ID belirten bu overload'ı çağır.
   */
  public static ProbeResult probeSlot(final Path libraryPath, final long slotID) {
    if (libraryPath == null) {
      throw new IllegalArgumentException("libraryPath null olamaz.");
    }
    return IaikPkcs11Signer.execute(
        libraryPath, "mekanizma-keşfi", () -> probeSlotOnce(libraryPath, slotID));
  }

  private static ProbeResult probeSlotOnce(Path libraryPath, long slotID) {
    try (IaikPkcs11Signer card = IaikPkcs11Signer.openPublic(libraryPath, slotID)) {
      IaikPkcs11Signer.TokenDetails tokenInfo = card.tokenDetails();
      long[] ckmList = card.mechanismList();
      if (ckmList.length == 0) {
        log.debug("C_GetMechanismList boş / okunamadı (slot={}, lib={}).", slotID, libraryPath);
        return new ProbeResult(libraryPath, slotID, tokenInfo, null, false);
      }
      List<MechanismEntry> entries = new ArrayList<MechanismEntry>(ckmList.length);
      for (long ckm : ckmList) {
        String name = Pkcs11Mechanisms.nameOf(ckm);
        MechanismInfo info = card.mechanismInfo(ckm);
        if (info != null) {
          entries.add(
              new MechanismEntry(
                  ckm,
                  name,
                  info.getMinKeySize(),
                  info.getMaxKeySize(),
                  info.getFlags(),
                  Pkcs11Mechanisms.decodeFlags(info.getFlags())));
        } else {
          entries.add(new MechanismEntry(ckm, name, -1L, -1L, 0L, Collections.<String>emptyList()));
        }
      }
      return new ProbeResult(libraryPath, slotID, tokenInfo, entries, true);
    }
  }

  /**
   * Kart serisini gizlilik için maskeler (ilk 4 + son 2 karakter); 6 karakter ve altı olduğu gibi
   * döner (eşleştirme mümkün olsun). Boş / null → null.
   */
  public static String maskSerial(String serial) {
    if (serial == null) {
      return null;
    }
    String trimmed = serial.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.length() <= 6) {
      return trimmed;
    }
    return trimmed.substring(0, 4) + "***" + trimmed.substring(trimmed.length() - 2);
  }

  /* ------------------- result types ------------------- */

  /**
   * Bir slot'un mekanizma listesi + token meta'sı. JSON dostu (controller doğrudan döner). Tüm
   * alanlar opsiyonel — okunamayanlar null'dir.
   */
  public static final class ProbeResult {
    private final Path libraryPath;
    private final long slotID;
    private final IaikPkcs11Signer.TokenDetails tokenInfo;
    private final List<MechanismEntry> mechanisms;
    private final boolean supported;

    ProbeResult(
        Path libraryPath,
        long slotID,
        IaikPkcs11Signer.TokenDetails tokenInfo,
        List<MechanismEntry> mechanisms,
        boolean supported) {
      this.libraryPath = libraryPath;
      this.slotID = slotID;
      this.tokenInfo = tokenInfo;
      this.mechanisms = mechanisms == null ? Collections.<MechanismEntry>emptyList() : mechanisms;
      this.supported = supported;
    }

    /** "Token yok" / "okunamadı" sonucu. Test fixture'ı için de kullanılır. */
    public static ProbeResult empty(Path libraryPath) {
      return new ProbeResult(libraryPath, -1L, null, null, false);
    }

    /**
     * Test fixture factory: gerçek PKCS#11 lib olmadan {@link
     * io.mersel.dss.agent.api.services.signature.SignatureProfileResolver} ve {@link
     * io.mersel.dss.agent.api.services.signature.MechanismCapabilityService} davranışını test etmek
     * için kullanılır.
     */
    public static ProbeResult forTest(List<String> mechanismNames) {
      List<MechanismEntry> entries =
          new java.util.ArrayList<MechanismEntry>(
              mechanismNames == null ? 0 : mechanismNames.size());
      if (mechanismNames != null) {
        for (String n : mechanismNames) {
          long ckm = Pkcs11Mechanisms.valueOf(n);
          entries.add(
              new MechanismEntry(ckm, n, -1L, -1L, 0L, java.util.Collections.<String>emptyList()));
        }
      }
      return new ProbeResult(null, -1L, null, entries, true);
    }

    public String getLibraryPath() {
      return libraryPath != null ? libraryPath.toString() : null;
    }

    public long getSlotID() {
      return slotID;
    }

    public boolean isSupported() {
      return supported;
    }

    public List<MechanismEntry> getMechanisms() {
      return mechanisms;
    }

    public String getTokenLabel() {
      return tokenInfo != null ? tokenInfo.getLabel() : null;
    }

    public String getTokenManufacturerId() {
      return tokenInfo != null ? tokenInfo.getManufacturerId() : null;
    }

    public String getTokenModel() {
      return tokenInfo != null ? tokenInfo.getModel() : null;
    }

    public String getTokenFirmwareVersion() {
      return tokenInfo != null ? tokenInfo.getFirmwareVersion() : null;
    }

    public String getTokenHardwareVersion() {
      return tokenInfo != null ? tokenInfo.getHardwareVersion() : null;
    }

    /**
     * Kartın o an raporladığı açık oturum sayısı ({@code CK_TOKEN_INFO.ulSessionCount}); sürücü
     * vermiyorsa {@code null}. Agent dışı uygulamaların kartı meşgul edip etmediğini görmek için.
     */
    public Long getTokenSessionCount() {
      return tokenInfo != null ? tokenInfo.getSessionCount() : null;
    }

    /** Kartın azami oturum sayısı ({@code ulMaxSessionCount}); bilinmiyorsa {@code null}. */
    public Long getTokenMaxSessionCount() {
      return tokenInfo != null ? tokenInfo.getMaxSessionCount() : null;
    }

    /**
     * Kart serisi gizlilik için maskelenir (ilk 4 + son 2 karakter) — destek için yeterli, kart tam
     * serisi log'a / response'a düşmez.
     */
    public String getTokenSerialMasked() {
      return maskSerial(tokenInfo == null ? null : tokenInfo.getSerialNumber());
    }

    /** Mekanizma sembolik isimlerinin tek-satır seti (tanılama JSON'u için kısa form). */
    public List<String> mechanismNames() {
      Set<String> names = new LinkedHashSet<String>(mechanisms.size());
      for (MechanismEntry e : mechanisms) {
        names.add(e.getName());
      }
      return new ArrayList<String>(names);
    }

    /** Token'ın listede yer alan ilk RSA imzalama mekanizmasını döner (yoksa null). */
    public String firstAvailable(List<String> candidates) {
      if (candidates == null || candidates.isEmpty()) return null;
      Set<String> have = new java.util.HashSet<String>(mechanismNames());
      for (String c : candidates) {
        if (have.contains(c)) return c;
      }
      return null;
    }
  }

  /** Tek bir mekanizma satırı. JSON dostu. */
  public static final class MechanismEntry {
    private final long ckm;
    private final String name;
    private final long minKeySize;
    private final long maxKeySize;
    private final long rawFlags;
    private final List<String> flags;

    MechanismEntry(
        long ckm,
        String name,
        long minKeySize,
        long maxKeySize,
        long rawFlags,
        List<String> flags) {
      this.ckm = ckm;
      this.name = name;
      this.minKeySize = minKeySize;
      this.maxKeySize = maxKeySize;
      this.rawFlags = rawFlags;
      this.flags = flags == null ? Collections.<String>emptyList() : flags;
    }

    public long getCkm() {
      return ckm;
    }

    public String getName() {
      return name;
    }

    public long getMinKeySize() {
      return minKeySize;
    }

    public long getMaxKeySize() {
      return maxKeySize;
    }

    public long getRawFlags() {
      return rawFlags;
    }

    public List<String> getFlags() {
      return flags;
    }
  }
}
