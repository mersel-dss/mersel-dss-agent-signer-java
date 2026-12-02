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
package io.mersel.dss.agent.api.services.smartcard;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.mersel.dss.agent.api.services.keystore.IaikPkcs11Signer;
import io.mersel.dss.agent.api.services.keystore.Pkcs11LibraryResolver;

/**
 * Layer 3 — PKCS#11 module probe.
 *
 * <p>L1 (exact ATR) ve L2 (historical-bytes regex) başarısız olduğunda devreye girer. Diskte
 * bulunan tüm vendor PKCS#11 lib'leri sırayla IAIK PKCS#11 wrapper ile yüklenip ({@code
 * C_Initialize}) {@code C_GetSlotList(tokenPresent=true)} sorulur; ilk "kart slot'unda token var"
 * yanıtı veren lib, kartın gerçek vendor'ünü ele verir. Oturum açılmaz, PIN istenmez.
 *
 * <h2>Maliyet ve performans</h2>
 *
 * Her lib denemesi pratikte 100ms-2s sürer (vendor lib JNI dlopen + C_Initialize + slot scan). Bu
 * yüzden:
 *
 * <ul>
 *   <li>Sadece diskte var olan lib'ler denenir (resolver bare-fallback yapmaz).
 *   <li>Sonuç (terminalName + ATR) anahtarıyla 30 saniyelik bellek-içi cache'lenir.
 *   <li>Cache miss durumlarında bile başarılı bir match bulunduğu anda kalan lib'ler atlanır.
 * </ul>
 *
 * <h2>Yan etki yönetimi</h2>
 *
 * Probe JCA provider kaydetmez, geçici dosya yazmaz ve karta oturum açmaz. Yüklenen modül {@link
 * IaikPkcs11Signer} modül cache'inde kalır (aynı lib sonradan imza için kullanılırsa ikinci {@code
 * C_Initialize} yapılmaz). Hata durumlarında native JNI {@code UnsatisfiedLinkError} dahil her şey
 * yutulur — yanlış vendor lib'inin yüklenmesi bütün servisi devirmemeli.
 *
 * <h2>Test edilebilirlik</h2>
 *
 * Native kabuk {@link ProbeStep} fonksiyonel arayüzü altında soyutlanmıştır; testler mock'lu
 * adımlar ile probe akışını JNI olmadan doğrular.
 */
@Component
public class Pkcs11ModuleProbe {

  private static final Logger log = LoggerFactory.getLogger(Pkcs11ModuleProbe.class);

  /** Probe cache TTL. Kart sabit kaldığı sürece sonucu tutmak için yeterince uzun. */
  static final long PROBE_CACHE_TTL_MS = 30_000L;

  private final CardTypeRegistry registry;
  private final Pkcs11LibraryResolver resolver;
  private final ProbeStep probeStep;
  private final ConcurrentMap<String, CachedProbe> cache =
      new ConcurrentHashMap<String, CachedProbe>();

  /**
   * Tek bir PKCS#11 lib'ini yükleyip slot'taki token'ı görmeye çalışan atomik adım. {@code true} →
   * bu lib gerçek kart vendor'üdür.
   */
  @FunctionalInterface
  public interface ProbeStep {
    boolean tryInit(Path libraryPath);
  }

  private static final class CachedProbe {
    final String cardTypeName; // null = known miss
    final long expiresAt;

    CachedProbe(String cardTypeName, long expiresAt) {
      this.cardTypeName = cardTypeName;
      this.expiresAt = expiresAt;
    }
  }

  @Autowired
  public Pkcs11ModuleProbe(CardTypeRegistry registry, Pkcs11LibraryResolver resolver) {
    this(registry, resolver, IaikPkcs11Signer::hasTokenPresent);
  }

  /** Test ctor — ProbeStep'i mock'lar. */
  public Pkcs11ModuleProbe(
      CardTypeRegistry registry, Pkcs11LibraryResolver resolver, ProbeStep probeStep) {
    this.registry = registry;
    this.resolver = resolver;
    this.probeStep = probeStep;
  }

  /**
   * Verilen terminal + ATR için kartın PKCS#11 lib'i üzerinden vendor'ünü tespit eder. L1/L2'den
   * sonra çağrılır.
   *
   * @param terminalName cache key parçası ({@code null} olabilir, fakat sonuç cache'lenmez)
   * @param atrHex cache key parçası — kart değiştiğinde cache otomatik bypass olur
   * @return tespit edilebilen ilk kart tipi; hiçbir lib slot'tan token okuyamadıysa boş
   */
  public Optional<CardType> probeCardType(String terminalName, String atrHex) {
    String cacheKey = buildCacheKey(terminalName, atrHex);
    long now = System.currentTimeMillis();
    if (cacheKey != null) {
      CachedProbe cached = cache.get(cacheKey);
      if (cached != null && cached.expiresAt > now) {
        log.debug(
            "L3 probe cache hit (terminal={}, atr={}): {}",
            terminalName,
            atrHex,
            cached.cardTypeName);
        if (cached.cardTypeName == null) return Optional.empty();
        return registry.getByName(cached.cardTypeName);
      }
    }

    Optional<CardType> match = doProbe(terminalName);
    if (cacheKey != null) {
      String name = match.isPresent() ? match.get().getName() : null;
      cache.put(cacheKey, new CachedProbe(name, now + PROBE_CACHE_TTL_MS));
    }
    return match;
  }

  private Optional<CardType> doProbe(String terminalName) {
    for (CardType cardType : registry.all()) {
      for (String libName : cardType.getLibraries()) {
        Pkcs11LibraryResolver.ResolutionResult result = resolver.resolveDetailed(libName, cardType);
        if (!result.isResolved() || result.usedBareFallback()) {
          log.debug("L3 probe atla: {}/{} diskte bulunamadı.", cardType.getName(), libName);
          continue;
        }
        Path libPath = result.getResolvedPath().get();
        boolean ok;
        try {
          ok = probeStep.tryInit(libPath);
        } catch (Throwable t) {
          // Native crash, UnsatisfiedLinkError → yut, devam et.
          log.debug(
              "L3 probe {} ({}): yüklenemedi ({})",
              cardType.getName(),
              libPath,
              t.getClass().getSimpleName() + ": " + t.getMessage());
          continue;
        }
        if (ok) {
          log.info(
              "L3 probe başarılı (terminal={}): kart tipi {} (lib={})",
              terminalName,
              cardType.getName(),
              libPath);
          return Optional.of(cardType);
        }
        log.debug("L3 probe {} ({}): token slot'ta görünmüyor.", cardType.getName(), libPath);
      }
    }
    log.debug("L3 probe (terminal={}): hiçbir vendor lib eşleşmedi.", terminalName);
    return Optional.empty();
  }

  private static String buildCacheKey(String terminalName, String atrHex) {
    if (terminalName == null || atrHex == null) return null;
    return terminalName + "::" + atrHex;
  }

  /** Cache'i manuel temizle (kart değişikliği şüphesinde). */
  public void invalidate() {
    cache.clear();
  }
}
