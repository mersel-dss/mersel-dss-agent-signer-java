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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xipki.pkcs11.wrapper.AttributeVector;
import org.xipki.pkcs11.wrapper.Mechanism;
import org.xipki.pkcs11.wrapper.MechanismInfo;
import org.xipki.pkcs11.wrapper.PKCS11Constants;
import org.xipki.pkcs11.wrapper.PKCS11Exception;
import org.xipki.pkcs11.wrapper.PKCS11Module;
import org.xipki.pkcs11.wrapper.Session;
import org.xipki.pkcs11.wrapper.Slot;
import org.xipki.pkcs11.wrapper.TokenInfo;
import org.xipki.pkcs11.wrapper.Version;

import io.mersel.dss.agent.api.exceptions.CertificateLookupException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;
import io.mersel.dss.agent.api.exceptions.SmartCardException;

/**
 * Akıllı kart (PKCS#11) ile konuşan <b>tek</b> kapı. PIN doğrulama, sertifika listeleme, mekanizma
 * keşfi, XAdES / counter-signature ve PAdES imzası bu sınıf üzerinden IAIK PKCS#11 Wrapper kod
 * tabanından türetilen {@code org.xipki:ipkcs11wrapper} ile doğrudan PKCS#11 çağrılarına iner. JDK
 * SunPKCS11 provider'ı hiçbir akıllı kart akışında kullanılmaz.
 *
 * <h2>Neden tek kapı?</h2>
 *
 * <p>SunPKCS11 her istekte yeni bir {@code Provider} kurar; provider'ın açtığı PKCS#11 oturumları
 * {@code Security.removeProvider} ve GC sonrasında bile kapanmaz. Ölçümle doğrulandı: her XAdES
 * imzası karta +1, her PIN doğrulaması +2 açık oturum bırakıyordu. Oturumlar agent ömrü boyunca
 * birikir; AKİS gibi sürücülerin sınırlı oturum tablosu dolunca {@code C_Login} {@code
 * CKR_SESSION_HANDLE_INVALID} ile düşer (sahada her 7. imzada bir tekrarlayan hata).
 *
 * <h2>Deterministik yaşam döngüsü</h2>
 *
 * <pre>
 *     IaikPkcs11Signer.execute(lib, "xades-imza", () -> {
 *       try (IaikPkcs11Signer card = IaikPkcs11Signer.open(lib, pin, terminal)) {
 *         NativeSigningKey key = card.findSigningKey(certId);
 *         return card.signData(key, "SHA-256", tbs).getSignature();
 *       } // C_Logout + C_CloseSession — kartta açık oturum kalmaz
 *     });
 * </pre>
 *
 * <ul>
 *   <li><b>Tek oturum / işlem:</b> {@link #open} bir oturum açar ve login olur; {@link #close}
 *       logout yapar ve oturumu kapatır. Havuz yok, GC'ye bırakılan oturum yok.
 *   <li><b>Kütüphane başına kilit:</b> aynı PKCS#11 kütüphanesine (kart sürücüsü) aynı anda tek
 *       işlem gider; kart donanımı zaten seri çalışır. Kilit {@link #LOCK_TIMEOUT_MILLIS} içinde
 *       alınamazsa {@code PKCS11_CARD_BUSY} döner (sonsuz bekleme yok).
 *   <li><b>Oturum kaybında otomatik kurtarma:</b> {@link #execute} işlemi {@code
 *       CKR_SESSION_HANDLE_INVALID} / {@code CKR_SESSION_CLOSED} / {@code CKR_USER_NOT_LOGGED_IN} /
 *       {@code CKR_CRYPTOKI_NOT_INITIALIZED} ile düşerse önce taze bir oturumla, o da düşerse
 *       sürücüyü ({@code C_Finalize + C_Initialize}) yeniden başlatarak tekrar dener. PIN
 *       hatalarında asla tekrar denemez (kart kilitlenme sayacı harcanmaz). Kurtarılamazsa {@code
 *       PKCS11_SESSION_LOST} döner.
 *   <li><b>Gözlemlenebilirlik:</b> {@link #diagnosticsSnapshot()} açık oturum sayacını, oturum
 *       kaybı / kurtarma / sürücü yeniden başlatma sayılarını destek paketine ve tanılama ekranına
 *       taşır.
 * </ul>
 *
 * <h2>Kart / sürücü uyumu</h2>
 *
 * <ul>
 *   <li>Sertifika seçimi PKCS#11 nesne handle'larıyla yapılır; aynı {@code CKA_ID}'yi paylaşan
 *       birden çok private key (NES Bulut / Kamu SM SIGN0 + SIGN1) {@code CKA_SIGN} + {@code
 *       CKA_KEY_TYPE} ile ayrıştırılır.
 *   <li>İmza, digest yazılımda hesaplanıp tek {@code C_Sign} ile atılır ({@code CKM_RSA_PKCS} +
 *       DigestInfo / {@code CKM_ECDSA}); yalnız birleşik mekanizma ({@code CKM_SHA256_RSA_PKCS}
 *       vb.) sunan kartlarda otomatik olarak ona geçilir. Çok parçalı {@code C_SignUpdate}
 *       kullanılmaz (AKİS / SafeSign raw-only firmware).
 *   <li>{@code C_Initialize} AKİS macOS/Linux'un {@code CKR_ARGUMENTS_BAD} patolojisine karşı
 *       NULL-args fallback'i içerir; bkz. {@link #initializeIdempotent}.
 * </ul>
 *
 * <p>Instance'lar thread-safe değildir; her işlem kendi instance'ını açar. {@link PKCS11Module}
 * kütüphane başına JVM ömrü boyunca tek instance'tır ({@code CKR_CRYPTOKI_ALREADY_INITIALIZED}
 * regresyonunu önlemek için) ve JVM kapanışında finalize edilir. xipki wrapper'ı kendi JNI
 * köprüsünü (jar içindeki {@code natives/...}) kullanır; JDK iç modüllerine erişim gerekmez.
 */
public final class IaikPkcs11Signer implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(IaikPkcs11Signer.class);

  /** PKCS#11 v2.40 — sık kullanılan key type sabitleri. */
  public static final long CKK_RSA = 0x00000000L;

  public static final long CKK_EC = 0x00000003L;

  /** Sık kullanılan mekanizmalar (parametre-siz). */
  public static final long CKM_RSA_PKCS = 0x00000001L;

  public static final long CKM_ECDSA = 0x00001041L;
  public static final long CKM_SHA224_RSA_PKCS = 0x00000046L;
  public static final long CKM_SHA256_RSA_PKCS = 0x00000040L;
  public static final long CKM_SHA384_RSA_PKCS = 0x00000041L;
  public static final long CKM_SHA512_RSA_PKCS = 0x00000042L;
  public static final long CKM_ECDSA_SHA224 = 0x00001043L;
  public static final long CKM_ECDSA_SHA256 = 0x00001044L;
  public static final long CKM_ECDSA_SHA384 = 0x00001045L;
  public static final long CKM_ECDSA_SHA512 = 0x00001046L;

  /** PKCS#11 v2.40 — kullanıcı tipi ve nesne attribute'ları (xipki long ID bekler). */
  private static final long CKU_USER = 1L;

  private static final long CKA_LABEL = 0x00000003L;
  private static final long CKA_ID = 0x00000102L;
  private static final long CKA_VALUE = 0x00000011L;
  private static final long CKA_KEY_TYPE = 0x00000100L;
  private static final long CKA_SIGN = 0x00000108L;

  /** PKCS#11 v2.40 §A dönüş kodları (yalnız bu sınıfın karar verdiği kodlar). */
  private static final long CKR_FUNCTION_NOT_SUPPORTED = 0x00000054L;

  private static final long CKR_KEY_FUNCTION_NOT_PERMITTED = 0x00000068L;
  private static final long CKR_MECHANISM_INVALID = 0x00000070L;
  private static final long CKR_MECHANISM_PARAM_INVALID = 0x00000071L;
  private static final long CKR_SESSION_COUNT = 0x000000B1L;
  private static final long CKR_TOKEN_WRITE_PROTECTED = 0x000000E2L;
  private static final long CKR_USER_ALREADY_LOGGED_IN = 0x00000100L;

  /**
   * {@code C_FindObjects} çağrılarında single-shot upper bound. Pratikte kart başına birkaç yüz
   * objeyi geçmez; {@code Integer.MAX_VALUE} bazı sürücülerde sorun çıkarabilir.
   */
  private static final int MAX_OBJECT_LIST = 1000;

  /** Karttaki sertifikalardan kurulan zincirin azami derinliği (döngü koruması). */
  private static final int MAX_CHAIN_DEPTH = 10;

  /**
   * {@link #execute} toplam deneme sayısı: 1 normal + 1 taze oturum + 1 sürücü yeniden başlatma.
   */
  static final int MAX_ATTEMPTS = 3;

  /** Oturum kaybı sonrası yeniden denemeden önce kısa bekleme (kart / sürücü toparlansın). */
  private static final long RETRY_BACKOFF_MILLIS = 300L;

  /**
   * Lib path → cached {@link ModuleEntry}. {@code C_Initialize} aynı lib için iki kez çağrılırsa
   * {@code CKR_CRYPTOKI_ALREADY_INITIALIZED} döner; bu cache'le önlenir. JVM shutdown hook sahiplik
   * bizdeyse module'leri finalize eder.
   */
  private static final Map<String, ModuleEntry> MODULE_CACHE =
      new ConcurrentHashMap<String, ModuleEntry>();

  /** Lib path → o kütüphaneye giden tüm PKCS#11 çağrılarını sıraya sokan adil kilit. */
  private static final Map<String, ReentrantLock> LIB_LOCKS =
      new ConcurrentHashMap<String, ReentrantLock>();

  /**
   * Operatör için escape hatch: {@code PKCS11_NULL_INIT_ARGS=true} env var (veya {@code
   * -Dpkcs11.nullInitArgs=true} system property) verildiğinde standart {@code module.initialize()}
   * denenmeden doğrudan NULL-args yoluna gidilir. Auto-detect zaten CKR_ARGUMENTS_BAD'da devreye
   * girer; bu bayrak trial-and-error'u atlatmak isteyen operatörler için.
   */
  private static final boolean FORCE_NULL_INIT_ARGS = readForceNullInitArgsFlag();

  /**
   * Kart kilidi için azami bekleme. Varsayılan 120 sn; {@code PKCS11_LOCK_TIMEOUT_SECONDS} env var
   * veya {@code -Dpkcs11.lockTimeoutSeconds} ile değiştirilebilir.
   */
  static final long LOCK_TIMEOUT_MILLIS = readLockTimeoutMillis();

  /* ------------------------- tanılama sayaçları ------------------------- */

  private static final AtomicInteger OPEN_SESSIONS = new AtomicInteger();
  private static final AtomicLong SESSIONS_OPENED = new AtomicLong();
  private static final AtomicLong SESSION_LOSS_EVENTS = new AtomicLong();
  private static final AtomicLong SESSION_LOSS_RECOVERED = new AtomicLong();
  private static final AtomicLong SESSION_LOSS_UNRECOVERED = new AtomicLong();
  private static final AtomicLong MODULE_RESETS = new AtomicLong();
  private static volatile String lastSessionLoss;

  static {
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                new Runnable() {
                  @Override
                  public void run() {
                    for (Map.Entry<String, ModuleEntry> entry : MODULE_CACHE.entrySet()) {
                      ModuleEntry me = entry.getValue();
                      if (me.owned) {
                        try {
                          me.module.finalize(null);
                        } catch (Throwable t) {
                          // Shutdown — sessiz; logger destroy edilmiş olabilir.
                        }
                      }
                    }
                    MODULE_CACHE.clear();
                  }
                },
                "iaik-pkcs11-shutdown"));
  }

  private static boolean readForceNullInitArgsFlag() {
    String envVal = System.getenv("PKCS11_NULL_INIT_ARGS");
    if (envVal != null && (envVal.equalsIgnoreCase("true") || envVal.equals("1"))) {
      return true;
    }
    String propVal = System.getProperty("pkcs11.nullInitArgs");
    return propVal != null && (propVal.equalsIgnoreCase("true") || propVal.equals("1"));
  }

  private static long readLockTimeoutMillis() {
    String raw = System.getProperty("pkcs11.lockTimeoutSeconds");
    if (raw == null || raw.trim().isEmpty()) {
      raw = System.getenv("PKCS11_LOCK_TIMEOUT_SECONDS");
    }
    long seconds = 120L;
    if (raw != null && !raw.trim().isEmpty()) {
      try {
        seconds = Math.max(1L, Long.parseLong(raw.trim()));
      } catch (NumberFormatException ignore) {
        // Geçersiz değer — varsayılanda kal.
      }
    }
    return TimeUnit.SECONDS.toMillis(seconds);
  }

  private final String libKey;
  private final ReentrantLock lock;
  private final Slot slot;
  private final Session session;
  private final boolean loggedIn;
  private long[] mechanismCache;
  private boolean closed;

  private IaikPkcs11Signer(
      String libKey, ReentrantLock lock, Slot slot, Session session, boolean loggedIn) {
    this.libKey = libKey;
    this.lock = lock;
    this.slot = slot;
    this.session = session;
    this.loggedIn = loggedIn;
  }

  /* ====================================================================== */
  /* Açma / kapama                                                          */
  /* ====================================================================== */

  /**
   * Token'a oturum açar ve {@code CKU_USER} olarak {@code C_Login} yapar. Birden fazla slot varsa
   * içinde token bulunan ilk slot kullanılır.
   *
   * @throws Pkcs11LibraryException kütüphane initialize edilemediğinde / oturum açılamadığında /
   *     kart meşgulken
   * @throws io.mersel.dss.agent.api.exceptions.Pkcs11AuthException PIN reddi (CKR_PIN_INCORRECT,
   *     CKR_PIN_LOCKED, ...)
   * @throws SmartCardException slot listesinde token yoksa (kart çekilmiş veya okuyucu boş)
   */
  public static IaikPkcs11Signer open(Path libraryPath, String pin) {
    return open(libraryPath, pin, null);
  }

  /**
   * {@link #open(Path, String)} ile aynı; ek olarak seçilen PC/SC okuyucu adını ({@code
   * terminalName}) alır ve aynı kütüphanede birden çok token-present slot varsa açıklaması okuyucu
   * adıyla eşleşen slot'u seçer (iki gerçek kart senaryosu). Eşleşme yoksa ilk token-present slot'a
   * düşülür.
   *
   * <p>Oturum mümkünse R/W açılır (SunPKCS11 ve önceki IAIK yolu ile aynı); token yazmaya kapalıysa
   * ({@code CKR_TOKEN_WRITE_PROTECTED}) R/O'ya düşülür. {@code C_Login} {@code
   * CKR_USER_ALREADY_LOGGED_IN} dönerse (önceki bir sürecin login'i asılı kalmış) PIN'in gerçekten
   * doğrulanması için logout + login yapılır.
   */
  public static IaikPkcs11Signer open(Path libraryPath, String pin, String terminalName) {
    requireLib(libraryPath);
    // BouncyCastle pozisyonunu sabit tut — PAdES CMS üretimi ve sertifika doğrulama BC'ye dayanır.
    BouncyCastleSetup.ensureRegistered();

    String key = libraryPath.toString();
    ReentrantLock lock = acquireLock(key, "kart oturumu");
    Session session = null;
    boolean success = false;
    try {
      ModuleEntry entry = moduleFor(libraryPath);
      Slot slot = selectSlot(tokenPresentSlots(entry, libraryPath), terminalName, libraryPath);
      session = openSession(slot, true, libraryPath);
      login(session, pin);
      IaikPkcs11Signer signer = new IaikPkcs11Signer(key, lock, slot, session, true);
      success = true;
      return signer;
    } finally {
      if (!success) {
        closeSessionQuietly(session);
        lock.unlock();
      }
    }
  }

  /**
   * Verilen slot'a <b>PIN'siz</b>, salt-okunur (R/O) bir public oturum açar. Sertifika listeleme ve
   * mekanizma keşfi için: PKCS#11 v2.40 §10.4 gereği {@code CKO_CERTIFICATE} nesneleri ve mekanizma
   * listesi login olmadan okunabilir; PIN sayacı harcanmaz.
   *
   * @throws SmartCardException slot artık token-present değilse (kart çekildi)
   */
  public static IaikPkcs11Signer openPublic(Path libraryPath, long slotId) {
    requireLib(libraryPath);
    String key = libraryPath.toString();
    ReentrantLock lock = acquireLock(key, "kart okuma");
    Session session = null;
    boolean success = false;
    try {
      ModuleEntry entry = moduleFor(libraryPath);
      Slot slot = null;
      for (Slot s : tokenPresentSlots(entry, libraryPath)) {
        if (s.getSlotID() == slotId) {
          slot = s;
          break;
        }
      }
      if (slot == null) {
        throw new SmartCardException(
            "PKCS#11 slot " + slotId + " artık takılı token içermiyor: " + libraryPath);
      }
      session = openSession(slot, false, libraryPath);
      IaikPkcs11Signer signer = new IaikPkcs11Signer(key, lock, slot, session, false);
      success = true;
      return signer;
    } finally {
      if (!success) {
        closeSessionQuietly(session);
        lock.unlock();
      }
    }
  }

  /**
   * Logout (login'li oturumda) + {@code C_CloseSession} + kilidi bırak. Idempotent. Hatalar yalnız
   * debug loglanır: oturum handle'ı zaten geçersizse kapatılacak bir şey kalmamıştır.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (loggedIn) {
        try {
          session.logout();
        } catch (Throwable t) {
          log.debug("C_Logout uyarısı (lib={}): {}", libKey, t.getMessage());
        }
      }
      closeSessionQuietly(session);
    } finally {
      if (lock.isHeldByCurrentThread()) {
        lock.unlock();
      } else {
        log.warn(
            "IaikPkcs11Signer.close() açan thread dışından çağrıldı; kart kilidi bırakılamadı"
                + " (lib={}).",
            libKey);
      }
    }
  }

  /* ====================================================================== */
  /* Kilit + oturum kaybı kurtarma                                          */
  /* ====================================================================== */

  /**
   * Kart üzerinde yapılan bir iş birimi. Gövde kendi {@link #open} / {@link #openPublic} çağrısını
   * yapar (try-with-resources); oturum kaybında gövde baştan çalıştırılır, bu yüzden gövde yan
   * etkisiz / tekrar edilebilir olmalıdır (çıktıyı en sonda yazın).
   */
  @FunctionalInterface
  public interface CardWork<T, E extends Exception> {
    T run() throws E;
  }

  /**
   * {@code work}'ü kütüphane kilidi altında çalıştırır; oturum kaybında (bkz. {@link
   * Pkcs11Errors#isSessionLoss}) önce taze bir oturumla, ardından sürücüyü yeniden başlatarak
   * toplam {@value #MAX_ATTEMPTS} deneme yapar. PIN / sertifika / algoritma hataları olduğu gibi
   * yukarı taşınır (tekrar denenmez).
   *
   * <p>İç içe çağrıda (aynı thread kilidi zaten tutuyorsa) tekrar deneme yapılmaz; dış {@code
   * execute} kurtarmayı üstlenir.
   *
   * @param operation tanılama / log için kısa işlem adı (ör. {@code "xades-imza"})
   * @throws Pkcs11LibraryException {@code PKCS11_SESSION_LOST} — tüm denemeler oturum kaybıyla
   *     düştüyse; {@code PKCS11_CARD_BUSY} — kilit zamanında alınamadıysa
   */
  public static <T, E extends Exception> T execute(
      Path libraryPath, String operation, CardWork<T, E> work) throws E {
    requireLib(libraryPath);
    String key = libraryPath.toString();
    ReentrantLock lock = acquireLock(key, operation);
    try {
      if (lock.getHoldCount() > 1) {
        return work.run();
      }
      Exception lastLoss = null;
      boolean resetBeforeNext = false;
      for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
        if (attempt > 1) {
          pause(RETRY_BACKOFF_MILLIS);
          if (resetBeforeNext || attempt == MAX_ATTEMPTS) {
            resetModule(key, operation);
          }
        }
        try {
          T result = work.run();
          if (lastLoss != null) {
            SESSION_LOSS_RECOVERED.incrementAndGet();
            log.warn(
                "PKCS#11 oturum kaybı kurtarıldı: işlem='{}' {}. denemede başarılı (lib={}).",
                operation,
                attempt,
                key);
          }
          return result;
        } catch (Exception e) {
          if (!Pkcs11Errors.isSessionLoss(e)) {
            throw e;
          }
          lastLoss = e;
          String ckr = Pkcs11Errors.extractCkrCode(e);
          resetBeforeNext = "CKR_CRYPTOKI_NOT_INITIALIZED".equals(ckr);
          recordSessionLoss(operation, key, ckr, attempt);
        }
      }
      SESSION_LOSS_UNRECOVERED.incrementAndGet();
      throw Pkcs11Errors.sessionLost(operation, lastLoss);
    } finally {
      lock.unlock();
    }
  }

  private static ReentrantLock lockFor(String libKey) {
    // ConcurrentHashMap.computeIfAbsent atomik — aynı kütüphane için tek kilit.
    return LIB_LOCKS.computeIfAbsent(libKey, k -> new ReentrantLock(true));
  }

  private static ReentrantLock acquireLock(String libKey, String operation) {
    ReentrantLock lock = lockFor(libKey);
    if (lock.isHeldByCurrentThread()) {
      lock.lock();
      return lock;
    }
    boolean acquired;
    try {
      acquired = lock.tryLock(LOCK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw new Pkcs11LibraryException(
          Pkcs11Errors.CARD_BUSY_CODE,
          "Akıllı kart beklenirken işlem kesildi (işlem: " + operation + ").",
          ie);
    }
    if (!acquired) {
      throw new Pkcs11LibraryException(
          Pkcs11Errors.CARD_BUSY_CODE,
          "Akıllı kart başka bir işlem tarafından kullanılıyor; "
              + TimeUnit.MILLISECONDS.toSeconds(LOCK_TIMEOUT_MILLIS)
              + " sn içinde serbest kalmadı (işlem: "
              + operation
              + ", lib: "
              + libKey
              + "). Önceki işlem bitince tekrar deneyin.",
          null);
    }
    return lock;
  }

  private static void recordSessionLoss(String operation, String libKey, String ckr, int attempt) {
    SESSION_LOSS_EVENTS.incrementAndGet();
    lastSessionLoss = Instant.now() + " " + operation + " " + (ckr == null ? "?" : ckr);
    log.warn(
        "PKCS#11 oturumu kayboldu ({}) — işlem='{}', deneme {}/{}, lib={}. {}",
        ckr,
        operation,
        attempt,
        MAX_ATTEMPTS,
        libKey,
        attempt < MAX_ATTEMPTS
            ? (attempt + 1 == MAX_ATTEMPTS
                ? "Sürücü yeniden başlatılıp tekrar denenecek."
                : "Taze oturumla tekrar denenecek.")
            : "Kurtarma denemeleri tükendi.");
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Kütüphanenin PKCS#11 modülünü düşürüp ({@code C_Finalize}, yalnız sahiplik bizdeyse) cache'ten
   * çıkarır; sonraki {@link #moduleFor} taze {@code C_Initialize} yapar. Yalnız kütüphane kilidi
   * tutulurken çağrılır — başka bir thread aynı modülü kullanıyor olamaz.
   */
  private static void resetModule(String libKey, String operation) {
    synchronized (IaikPkcs11Signer.class) {
      ModuleEntry me = MODULE_CACHE.remove(libKey);
      if (me == null) {
        return;
      }
      MODULE_RESETS.incrementAndGet();
      log.warn(
          "PKCS#11 sürücüsü yeniden başlatılıyor (C_Finalize + C_Initialize) — işlem='{}', lib={},"
              + " sahiplik={}.",
          operation,
          libKey,
          me.owned ? "agent" : "paylaşımlı");
      if (me.owned) {
        try {
          me.module.finalize(null);
        } catch (Throwable t) {
          log.debug("C_Finalize uyarısı (lib={}): {}", libKey, t.getMessage());
        }
      }
    }
  }

  /* ====================================================================== */
  /* Slot keşfi                                                              */
  /* ====================================================================== */

  /**
   * İçinde token bulunan tüm slot'ların {@code slotID}'leri. Token yoksa boş dizi.
   *
   * @throws Pkcs11LibraryException kütüphane yüklenemez / initialize edilemezse
   */
  public static long[] tokenPresentSlotIds(Path libraryPath) {
    requireLib(libraryPath);
    String key = libraryPath.toString();
    ReentrantLock lock = acquireLock(key, "slot listesi");
    try {
      Slot[] slots;
      try {
        slots = moduleFor(libraryPath).module.getSlotList(true);
      } catch (PKCS11Exception e) {
        throw new Pkcs11LibraryException(
            "C_GetSlotList başarısız (" + libraryPath + "): " + e.getMessage(), e);
      }
      if (slots == null) {
        return new long[0];
      }
      long[] ids = new long[slots.length];
      for (int i = 0; i < slots.length; i++) {
        ids[i] = slots[i].getSlotID();
      }
      return ids;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Kütüphanede token-present en az bir slot var mı? Kart tipi keşfinde (L3 modül probe) "bu sürücü
   * takılı kartı görüyor mu?" sorusu için. Hiçbir hata fırlatmaz — yanlış vendor kütüphanesinin
   * yüklenememesi ({@code UnsatisfiedLinkError} dahil) {@code false} demektir.
   */
  public static boolean hasTokenPresent(Path libraryPath) {
    if (libraryPath == null) {
      return false;
    }
    try {
      return tokenPresentSlotIds(libraryPath).length > 0;
    } catch (Throwable t) {
      log.debug(
          "Token-present kontrolü başarısız (lib={}): {}",
          libraryPath,
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return false;
    }
  }

  /**
   * İçinde <b>token (kart) takılı</b> olan ilk slot'un PKCS#11 {@code slotID}'sini döndürür. {@link
   * #open}'ın izlediği "ilk token-present slot" mantığıyla birebir aynıdır. Best-effort: native lib
   * yüklenemez, modül init edilemez veya slot okunamazsa boş döner.
   */
  public static OptionalLong findTokenPresentSlotId(Path libraryPath) {
    return findTokenPresentSlotId(libraryPath, null);
  }

  /**
   * {@link #findTokenPresentSlotId(Path)} ile aynı; ek olarak seçilen PC/SC okuyucu adını ({@code
   * terminalName}) alır. Aynı kütüphanede birden çok token-present slot varsa (iki gerçek kart)
   * açıklaması okuyucu adıyla eşleşen slot'un {@code slotID}'sini döndürür; eşleşme yoksa ilk
   * token-present slot'a düşülür. Boş sanal okuyucular ({@code getSlotList(true)}) zaten elenir.
   */
  public static OptionalLong findTokenPresentSlotId(Path libraryPath, String terminalName) {
    if (libraryPath == null) {
      return OptionalLong.empty();
    }
    try {
      String key = libraryPath.toString();
      ReentrantLock lock = acquireLock(key, "slot tespiti");
      try {
        Slot[] slots = moduleFor(libraryPath).module.getSlotList(true);
        if (slots == null || slots.length == 0) {
          log.debug("Token-present slot bulunamadı (lib={}).", libraryPath);
          return OptionalLong.empty();
        }
        long slotId = selectSlot(slots, terminalName, libraryPath).getSlotID();
        log.debug(
            "Token-present slot tespit edildi (lib={}): slotID={} ({} aday slot).",
            libraryPath,
            slotId,
            slots.length);
        return OptionalLong.of(slotId);
      } finally {
        lock.unlock();
      }
    } catch (Throwable t) {
      log.debug(
          "Token-present slot tespiti başarısız (lib={}): {}",
          libraryPath,
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return OptionalLong.empty();
    }
  }

  /**
   * Verilen kütüphanedeki token-present slot'lar arasından açıklaması ({@code
   * SlotInfo.getSlotDescription()}, PC/SC okuyucu adı) {@code terminalName} ile eşleşen slot'un
   * {@code slotID}'sini döndürür. <b>Yalnız kesin eşleşmede</b> dolu döner; {@code terminalName}
   * boşsa, eşleşme yoksa veya native katman patlarsa {@link OptionalLong#empty()} döner.
   *
   * <p>Sertifika listeleme ({@link Pkcs11PublicCertificateReader}) gibi "ya doğru karta daralt ya
   * da olduğu gibi bırak" semantiği isteyen akışlar için. (İmza yolu eşleşme yoksa ilk
   * token-present slot'a düşer — bkz. {@link #selectSlot}; listeleme ise eşleşme yoksa tüm slotları
   * okumaya devam eder, kullanıcının kartını gizlememek için.)
   */
  public static OptionalLong matchSlotIdByTerminal(Path libraryPath, String terminalName) {
    if (libraryPath == null || terminalName == null || terminalName.trim().isEmpty()) {
      return OptionalLong.empty();
    }
    try {
      String key = libraryPath.toString();
      ReentrantLock lock = acquireLock(key, "slot eşleme");
      try {
        Slot[] slots = moduleFor(libraryPath).module.getSlotList(true);
        if (slots == null || slots.length == 0) {
          return OptionalLong.empty();
        }
        Slot matched = matchSlot(slots, terminalName);
        if (matched == null) {
          log.debug(
              "matchSlotIdByTerminal: terminalName='{}' hiçbir slot açıklamasıyla eşleşmedi"
                  + " ({} aday slot, lib={}).",
              terminalName,
              slots.length,
              libraryPath);
          return OptionalLong.empty();
        }
        log.debug(
            "matchSlotIdByTerminal: terminalName='{}' → slotID={} (lib={}).",
            terminalName,
            matched.getSlotID(),
            libraryPath);
        return OptionalLong.of(matched.getSlotID());
      } finally {
        lock.unlock();
      }
    } catch (Throwable t) {
      log.debug(
          "matchSlotIdByTerminal başarısız (lib={}): {}",
          libraryPath,
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return OptionalLong.empty();
    }
  }

  private static Slot[] tokenPresentSlots(ModuleEntry entry, Path libraryPath) {
    Slot[] slots;
    try {
      slots = entry.module.getSlotList(true);
    } catch (PKCS11Exception p11e) {
      throw new Pkcs11LibraryException(
          "C_GetSlotList başarısız (" + libraryPath + "): " + p11e.getMessage(), p11e);
    }
    if (slots == null || slots.length == 0) {
      throw new SmartCardException("PKCS#11 kütüphanesi için takılı token yok: " + libraryPath);
    }
    for (Slot s : slots) {
      // Etiket / CKA_LABEL UTF-8 çözülsün (Türkçe karakterli alias'lar listeleme ile imza arasında
      // aynı kalmalı). xipki varsayılanı zaten true; açıkça sabitliyoruz.
      s.setUseUtf8Encoding(true);
    }
    return slots;
  }

  /**
   * Token-present slot listesinden imza için kullanılacak slot'u seçer.
   *
   * <ul>
   *   <li>{@code terminalName} verilmemişse veya tek slot varsa → {@code slots[0]} (boş sanal
   *       okuyucular {@code getSlotList(true)} tarafından zaten elenmiştir).
   *   <li>{@code terminalName} verilmiş ve birden çok token-present slot varsa (iki gerçek kart) →
   *       {@code SlotInfo.getSlotDescription()} (PKCS#11 v2.40 §3.2: PC/SC tabanlı kütüphanelerde
   *       okuyucu adıdır) seçilen okuyucu adıyla eşleşen slot. Eşleşme yoksa {@code slots[0]}'a
   *       düşülür ve uyarı loglanır (yanlış kart riski operatöre görünür olsun diye).
   * </ul>
   */
  private static Slot selectSlot(Slot[] slots, String terminalName, Path libForLog) {
    if (terminalName != null && !terminalName.trim().isEmpty() && slots.length > 1) {
      Slot matched = matchSlot(slots, terminalName);
      if (matched != null) {
        log.info(
            "terminalName='{}' eşleşen slot seçildi → slotID={} (lib={}).",
            terminalName,
            matched.getSlotID(),
            libForLog);
        return matched;
      }
      log.warn(
          "terminalName='{}' hiçbir token-present slot açıklamasıyla eşleşmedi; {} aday slot var,"
              + " ilki seçiliyor (lib={}). İki gerçek kart takılıysa yanlış kart seçilebilir —"
              + " okuyucu adı ile slot açıklaması uyumunu kontrol edin.",
          terminalName,
          slots.length,
          libForLog);
    }
    return slots[0];
  }

  /**
   * Slot dizisinden açıklaması {@code terminalName} ile eşleşeni bulur (normalize: trim + tek
   * boşluk + küçük harf; tam/contains iki yönlü). Eşleşme yoksa {@code null}.
   */
  private static Slot matchSlot(Slot[] slots, String terminalName) {
    if (slots == null || terminalName == null || terminalName.trim().isEmpty()) {
      return null;
    }
    String wanted = normalizeReaderName(terminalName);
    for (Slot slot : slots) {
      String desc;
      try {
        desc = slot.getSlotInfo().getSlotDescription();
      } catch (Throwable t) {
        continue; // slot info okunamadı — sıradakine bak
      }
      String got = normalizeReaderName(desc);
      if (!got.isEmpty() && (got.equals(wanted) || got.contains(wanted) || wanted.contains(got))) {
        return slot;
      }
    }
    return null;
  }

  /**
   * PC/SC okuyucu adı ↔ slot açıklaması karşılaştırması için normalize (trim + tek boşluk + lc).
   */
  private static String normalizeReaderName(String s) {
    if (s == null) {
      return "";
    }
    return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
  }

  /* ====================================================================== */
  /* Oturum / login                                                          */
  /* ====================================================================== */

  private static Session openSession(Slot slot, boolean preferReadWrite, Path libraryPath) {
    Session s;
    try {
      try {
        s = slot.getToken().openSession(preferReadWrite);
      } catch (PKCS11Exception e) {
        if (!preferReadWrite || e.getErrorCode() != CKR_TOKEN_WRITE_PROTECTED) {
          throw e;
        }
        log.debug("Token yazmaya kapalı; R/O oturuma düşülüyor (lib={}).", libraryPath);
        s = slot.getToken().openSession(false);
      }
    } catch (PKCS11Exception e) {
      if (e.getErrorCode() == CKR_SESSION_COUNT) {
        throw new Pkcs11LibraryException(
            Pkcs11Errors.SESSION_LIMIT_CODE,
            "Kartın oturum tablosu dolu (CKR_SESSION_COUNT). Kartı aynı anda kullanan başka bir"
                + " uygulamayı kapatın veya kartı çıkarıp takın.",
            e);
      }
      throw Pkcs11Errors.toException(e, "C_OpenSession");
    }
    OPEN_SESSIONS.incrementAndGet();
    SESSIONS_OPENED.incrementAndGet();
    return s;
  }

  private static void closeSessionQuietly(Session s) {
    if (s == null) {
      return;
    }
    try {
      s.closeSession();
    } catch (Throwable t) {
      log.debug("C_CloseSession uyarısı: {}", t.getMessage());
    } finally {
      OPEN_SESSIONS.decrementAndGet();
    }
  }

  private static void login(Session session, String pin) {
    // Boş PIN → NULL_PTR (PKCS#11 §5.6: korumalı kimlik doğrulama yolu / pinpad okuyucu).
    char[] pinChars = (pin == null || pin.isEmpty()) ? null : pin.toCharArray();
    try {
      try {
        session.login(CKU_USER, pinChars);
      } catch (PKCS11Exception e) {
        if (e.getErrorCode() != CKR_USER_ALREADY_LOGGED_IN) {
          throw e;
        }
        // Uygulama-düzeyi login state'i önceki bir işlemden asılı kalmış. PIN'i gerçekten
        // doğrulamadan "geçerli" demek yanlış olur: logout + login.
        log.info("C_Login → CKR_USER_ALREADY_LOGGED_IN; PIN doğrulaması için logout + login.");
        try {
          session.logout();
        } catch (PKCS11Exception ignore) {
          // logout başarısızsa ikinci login yine ALREADY_LOGGED_IN döner; aşağıda tolere edilir.
        }
        try {
          session.login(CKU_USER, pinChars);
        } catch (PKCS11Exception e2) {
          if (e2.getErrorCode() != CKR_USER_ALREADY_LOGGED_IN) {
            throw e2;
          }
          log.warn("Sürücü logout sonrası da CKR_USER_ALREADY_LOGGED_IN döndü; devam ediliyor.");
        }
      }
    } catch (PKCS11Exception e) {
      throw Pkcs11Errors.toException(e, "C_Login");
    } finally {
      if (pinChars != null) {
        Arrays.fill(pinChars, '\0');
      }
    }
  }

  /* ====================================================================== */
  /* Token bilgisi / mekanizmalar                                            */
  /* ====================================================================== */

  public long getSlotId() {
    return slot.getSlotID();
  }

  /** {@code C_GetTokenInfo}; okunamazsa {@code null}. */
  public TokenDetails tokenDetails() {
    ensureOpen();
    try {
      return TokenDetails.of(slot.getToken().getTokenInfo());
    } catch (Throwable t) {
      log.debug("C_GetTokenInfo başarısız (lib={}): {}", libKey, t.getMessage());
      return null;
    }
  }

  /**
   * {@code C_GetMechanismList}. Sürücü listeyi veremezse boş dizi (xipki hatayı yutar); çağıran boş
   * listeyi "bilinmiyor" olarak yorumlamalıdır.
   */
  public long[] mechanismList() {
    ensureOpen();
    if (mechanismCache == null) {
      long[] list;
      try {
        list = slot.getToken().getMechanismList();
      } catch (Throwable t) {
        log.debug("C_GetMechanismList başarısız (lib={}): {}", libKey, t.getMessage());
        list = null;
      }
      mechanismCache = list == null ? new long[0] : list;
    }
    return mechanismCache.clone();
  }

  /** {@code C_GetMechanismInfo}; okunamazsa {@code null}. */
  public MechanismInfo mechanismInfo(long ckm) {
    ensureOpen();
    try {
      return slot.getToken().getMechanismInfo(ckm);
    } catch (Throwable t) {
      return null;
    }
  }

  /* ====================================================================== */
  /* Sertifika / anahtar                                                     */
  /* ====================================================================== */

  /**
   * Karttaki tüm X.509 sertifikalarını okur. Alias: {@code CKA_LABEL} → {@code CKA_ID} (hex, küçük
   * harf) → {@code "cert-<handle>"}. Login gerektirmez ({@link #openPublic} oturumunda çalışır).
   */
  public List<TokenCertificate> readCertificates() {
    ensureOpen();
    List<CertEntry> entries = scanCertificates(certificateFactory());
    List<TokenCertificate> out = new ArrayList<TokenCertificate>(entries.size());
    for (CertEntry e : entries) {
      String alias;
      if (e.label != null) {
        alias = e.label;
      } else if (e.idHex != null) {
        alias = e.idHex.toLowerCase(Locale.ROOT);
      } else {
        alias = "cert-" + Long.toHexString(e.handle);
      }
      out.add(new TokenCertificate(alias, e.certificate));
    }
    return out;
  }

  /**
   * Karttaki tüm X.509 sertifikalarını tarar; identifier ile eşleşeni döner. Identifier sırası:
   *
   * <ol>
   *   <li>PKCS#11 {@code CKA_LABEL}
   *   <li>{@code CKA_ID} (hex)
   *   <li>X.509 serial number (büyük harf hex; baştaki 0 normalleştirilir)
   *   <li>SHA-1 thumbprint
   * </ol>
   *
   * <p>Cert bulunduktan sonra aynı CKA_ID üzerindeki private key'ler {@code CKA_KEY_TYPE} (cert
   * public key tipine eşle) + {@code CKA_SIGN=TRUE} filtreleriyle ayrıştırılır. Zincir, kartta
   * bulunan üst sertifikalarla (issuer DN + imza doğrulaması) tamamlanır.
   *
   * @throws CertificateLookupException eşleşen cert yoksa veya imza-yetkili key yoksa
   */
  public NativeSigningKey findSigningKey(String identifier) {
    if (identifier == null || identifier.trim().isEmpty()) {
      throw new IllegalArgumentException("identifier boş olamaz.");
    }
    ensureOpen();
    String trimmed = identifier.trim();
    String normalisedHex =
        trimmed.replaceAll("\\s+", "").replaceFirst("^0x", "").toUpperCase(Locale.ROOT);
    BigInteger asBigInt;
    try {
      asBigInt = new BigInteger(normalisedHex, 16);
    } catch (NumberFormatException nfe) {
      asBigInt = null;
    }

    List<CertEntry> certs = scanCertificates(certificateFactory());
    if (certs.isEmpty()) {
      throw new CertificateLookupException("Kartta CKO_CERTIFICATE nesnesi yok.");
    }

    CertEntry match = null;
    for (CertEntry c : certs) {
      if (c.label != null && c.label.equalsIgnoreCase(trimmed)) {
        match = c;
        break;
      }
      if (c.idHex != null && c.idHex.equalsIgnoreCase(normalisedHex)) {
        match = c;
        break;
      }
      String serialHex = c.certificate.getSerialNumber().toString(16).toUpperCase(Locale.ROOT);
      if (asBigInt != null && c.certificate.getSerialNumber().equals(asBigInt)) {
        match = c;
        break;
      }
      if (serialHex.equalsIgnoreCase(normalisedHex)) {
        match = c;
        break;
      }
      String thumb = sha1HexThumbprint(c.certificate);
      if (thumb != null && thumb.equalsIgnoreCase(normalisedHex)) {
        match = c;
        break;
      }
    }
    if (match == null) {
      throw new CertificateLookupException(
          "Kartta '" + identifier + "' tanımlayıcısıyla eşleşen sertifika yok.");
    }

    long expectedKeyType = expectedKeyType(match.certificate);
    long privateKeyHandle = locatePrivateKey(match.idBytes, match.label, expectedKeyType);

    return new NativeSigningKey(
        match.certificate,
        buildTokenChain(match.certificate, certs),
        privateKeyHandle,
        expectedKeyType);
  }

  /* ====================================================================== */
  /* İmza                                                                    */
  /* ====================================================================== */

  /**
   * {@code C_SignInit(mech, keyHandle) + C_Sign(data)} — tek parça. Parametre-siz mekanizmalar
   * (CKM_RSA_PKCS, CKM_ECDSA, CKM_SHA256_RSA_PKCS, ...) için.
   *
   * @return ham PKCS#11 imza byte'ları (RSASSA-PKCS#1 v1.5 imza bloğu; ECDSA için R||S fixed-width
   *     concat)
   */
  public byte[] sign(NativeSigningKey key, long pkcs11Mechanism, byte[] data) {
    ensureOpen();
    if (key == null) {
      throw new IllegalArgumentException("key null olamaz.");
    }
    if (data == null) {
      throw new IllegalArgumentException("data null olamaz.");
    }
    try {
      byte[] sig = session.signSingle(new Mechanism(pkcs11Mechanism), key.privateKeyHandle, data);
      if (sig == null || sig.length == 0) {
        throw new Pkcs11LibraryException(
            "C_Sign boş imza döndürdü (mech=" + mechanismName(pkcs11Mechanism) + ").");
      }
      return sig;
    } catch (PKCS11Exception e) {
      throw new Pkcs11LibraryException(
          "C_Sign başarısız (mech=" + mechanismName(pkcs11Mechanism) + "): " + e.getMessage(), e);
    }
  }

  /**
   * {@code data}'yı {@code digestJca} ile imzalar ve kartın desteklediği en uygun mekanizmayı
   * seçer:
   *
   * <ol>
   *   <li>Ham mekanizma ({@code CKM_RSA_PKCS} + DigestInfo / {@code CKM_ECDSA} + hash) listede
   *       varsa veya liste okunamıyorsa: digest yazılımda, tek {@code C_Sign}. AKİS / SafeSign
   *       raw-only firmware'lerinin bilinen tek çalışan yolu.
   *   <li>Kart ham mekanizmayı reddederse ({@code CKR_MECHANISM_INVALID}, {@code
   *       CKR_FUNCTION_NOT_SUPPORTED}, ...) ve birleşik mekanizma ({@code CKM_SHA256_RSA_PKCS},
   *       {@code CKM_ECDSA_SHA384}, ...) mevcutsa ona geçilir (veri tek parça verilir).
   *   <li>Liste yalnız birleşik mekanizmayı içeriyorsa doğrudan o kullanılır.
   * </ol>
   *
   * @param digestJca {@code SHA-224 | SHA-256 | SHA-384 | SHA-512}
   * @return ham imza (RSA PKCS#1 v1.5 blok / ECDSA R||S) + kullanılan mekanizma
   */
  public SignatureResult signData(NativeSigningKey key, String digestJca, byte[] data) {
    ensureOpen();
    if (key == null) {
      throw new IllegalArgumentException("key null olamaz.");
    }
    if (data == null) {
      throw new IllegalArgumentException("data null olamaz.");
    }
    boolean ec = key.isEc();
    long raw = ec ? CKM_ECDSA : CKM_RSA_PKCS;
    long hashed = hashedMechanism(ec, digestJca);
    long[] mechs = mechanismList();
    boolean listKnown = mechs.length > 0;
    boolean rawListed = contains(mechs, raw);
    boolean hashedListed = hashed >= 0 && contains(mechs, hashed);

    if (rawListed || !listKnown || !hashedListed) {
      byte[] hash = digest(digestJca, data);
      byte[] rawInput = ec ? hash : rsaDigestInfo(hash, digestJca);
      try {
        return new SignatureResult(sign(key, raw, rawInput), raw);
      } catch (Pkcs11LibraryException e) {
        boolean hashedPossible = hashed >= 0 && (hashedListed || !listKnown);
        if (!hashedPossible || !isMechanismRejected(e)) {
          throw e;
        }
        log.info(
            "Kart ham mekanizmayı reddetti ({}); birleşik mekanizmaya geçiliyor ({}).",
            Pkcs11Errors.extractCkrCode(e),
            mechanismName(hashed));
      }
    }
    return new SignatureResult(sign(key, hashed, data), hashed);
  }

  private static boolean isMechanismRejected(Throwable t) {
    String ckr = Pkcs11Errors.extractCkrCode(t);
    if (ckr == null) {
      return false;
    }
    return ckr.equals(PKCS11Constants.ckrCodeToName(CKR_MECHANISM_INVALID))
        || ckr.equals(PKCS11Constants.ckrCodeToName(CKR_MECHANISM_PARAM_INVALID))
        || ckr.equals(PKCS11Constants.ckrCodeToName(CKR_FUNCTION_NOT_SUPPORTED))
        || ckr.equals(PKCS11Constants.ckrCodeToName(CKR_KEY_FUNCTION_NOT_PERMITTED));
  }

  private static long hashedMechanism(boolean ec, String digestJca) {
    String alg = digestJca == null ? "" : digestJca.toUpperCase(Locale.ROOT);
    switch (alg) {
      case "SHA-224":
        return ec ? CKM_ECDSA_SHA224 : CKM_SHA224_RSA_PKCS;
      case "SHA-256":
        return ec ? CKM_ECDSA_SHA256 : CKM_SHA256_RSA_PKCS;
      case "SHA-384":
        return ec ? CKM_ECDSA_SHA384 : CKM_SHA384_RSA_PKCS;
      case "SHA-512":
        return ec ? CKM_ECDSA_SHA512 : CKM_SHA512_RSA_PKCS;
      default:
        return -1L;
    }
  }

  private static byte[] digest(String digestJca, byte[] data) {
    try {
      return MessageDigest.getInstance(digestJca).digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalArgumentException("Desteklenmeyen digest algoritması: " + digestJca, e);
    }
  }

  /** {@code CKM_*} kodunun sembolik adı (log / tanılama). */
  public static String mechanismName(long ckm) {
    return Pkcs11Mechanisms.nameOf(ckm);
  }

  /**
   * EMSA-PKCS1-v1_5 (RFC 8017 §9.2) için DigestInfo (DER) prefix'ini hash byte'larının başına
   * ekler. {@code CKM_RSA_PKCS} ham PKCS#1 v1.5 padding yapar ama DigestInfo encoding'ini bizden
   * bekler. SHA-224 / SHA-256 / SHA-384 / SHA-512 destekli.
   */
  public static byte[] rsaDigestInfo(byte[] hash, String digestJca) {
    if (hash == null) {
      throw new IllegalArgumentException("hash null olamaz.");
    }
    String alg = digestJca == null ? "" : digestJca.toUpperCase(Locale.ROOT);
    byte oidLast;
    int expectedLen;
    switch (alg) {
      case "SHA-224":
        oidLast = 0x04;
        expectedLen = 28;
        break;
      case "SHA-256":
        oidLast = 0x01;
        expectedLen = 32;
        break;
      case "SHA-384":
        oidLast = 0x02;
        expectedLen = 48;
        break;
      case "SHA-512":
        oidLast = 0x03;
        expectedLen = 64;
        break;
      default:
        throw new IllegalArgumentException(
            "Desteklenmeyen RSA DigestInfo algoritması: " + digestJca);
    }
    if (hash.length != expectedLen) {
      throw new IllegalArgumentException(
          digestJca + " hash uzunluğu " + expectedLen + " olmalı, gelen: " + hash.length);
    }
    // SEQUENCE { SEQUENCE { OID 2.16.840.1.101.3.4.2.x, NULL }, OCTET STRING hash }
    byte[] prefix =
        new byte[] {
          0x30,
          (byte) (0x11 + expectedLen),
          0x30,
          0x0d,
          0x06,
          0x09,
          0x60,
          (byte) 0x86,
          0x48,
          0x01,
          0x65,
          0x03,
          0x04,
          0x02,
          oidLast,
          0x05,
          0x00,
          0x04,
          (byte) expectedLen
        };
    byte[] out = new byte[prefix.length + hash.length];
    System.arraycopy(prefix, 0, out, 0, prefix.length);
    System.arraycopy(hash, 0, out, prefix.length, hash.length);
    return out;
  }

  /* ====================================================================== */
  /* Nesne tarama yardımcıları                                               */
  /* ====================================================================== */

  private static CertificateFactory certificateFactory() {
    try {
      return CertificateFactory.getInstance("X.509");
    } catch (CertificateException e) {
      throw new CertificateLookupException(
          "X.509 CertificateFactory bulunamadı: " + e.getMessage(), e);
    }
  }

  private List<CertEntry> scanCertificates(CertificateFactory cf) {
    long[] handles;
    try {
      handles = session.findObjectsSingle(AttributeVector.newX509Certificate(), MAX_OBJECT_LIST);
    } catch (PKCS11Exception e) {
      throw new Pkcs11LibraryException("C_FindObjects (cert) başarısız: " + e.getMessage(), e);
    }
    if (handles == null || handles.length == 0) {
      return new ArrayList<CertEntry>();
    }
    List<CertEntry> result = new ArrayList<CertEntry>(handles.length);
    for (long handle : handles) {
      CertEntry e = readCertEntry(handle, cf);
      if (e != null) {
        result.add(e);
      }
    }
    return result;
  }

  /**
   * Sertifika nesnesinin {@code CKA_LABEL / CKA_ID / CKA_VALUE} değerlerini okur. Bazı sürücüler
   * birleşik {@code C_GetAttributeValue}'da tek attribute eksikse tüm çağrıyı reddeder; o durumda
   * attribute'lar tek tek okunur.
   */
  private CertEntry readCertEntry(long handle, CertificateFactory cf) {
    String label = null;
    byte[] idBytes = null;
    byte[] derValue = null;
    try {
      AttributeVector attrs = session.getAttrValues(handle, CKA_LABEL, CKA_ID, CKA_VALUE);
      label = trimToNull(attrs.label());
      idBytes = attrs.id();
      derValue = attrs.value();
    } catch (PKCS11Exception combined) {
      if (Pkcs11Errors.isSessionLoss(combined)) {
        throw new Pkcs11LibraryException(
            "C_GetAttributeValue (cert) başarısız: " + combined.getMessage(), combined);
      }
      derValue = readByteAttr(handle, CKA_VALUE);
      try {
        label = trimToNull(session.getAttrValues(handle, CKA_LABEL).label());
      } catch (PKCS11Exception ignore) {
        // CKA_LABEL opsiyonel — alias CKA_ID / handle'a düşer.
      }
      idBytes = readByteAttr(handle, CKA_ID);
    }
    if (derValue == null || derValue.length == 0) {
      return null;
    }
    try {
      X509Certificate cert =
          (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(derValue));
      return new CertEntry(handle, label, idBytes, toHex(idBytes), cert);
    } catch (CertificateException e) {
      log.debug("Cert objesi parse edilemedi (handle={}): {}", handle, e.getMessage());
      return null;
    }
  }

  private byte[] readByteAttr(long handle, long attr) {
    try {
      AttributeVector v = session.getAttrValues(handle, attr);
      return v == null ? null : v.getByteArrayAttrValue(attr);
    } catch (PKCS11Exception e) {
      log.debug(
          "Attribute okunamadı (handle={}, attr=0x{}): {}",
          handle,
          Long.toHexString(attr),
          e.getMessage());
      return null;
    }
  }

  private long locatePrivateKey(byte[] certIdBytes, String certLabel, long expectedKeyType) {
    // Önce CKA_ID match'iyle private key tara — template-filter native tarafta daraltır.
    AttributeVector keyTemplate = AttributeVector.newPrivateKey();
    if (certIdBytes != null && certIdBytes.length > 0) {
      keyTemplate.id(certIdBytes);
    }
    long[] handles;
    try {
      handles = session.findObjectsSingle(keyTemplate, MAX_OBJECT_LIST);
      if (handles == null || handles.length == 0) {
        // Filtreleyince eşleşme olmadıysa: template'i gevşetip cert label'a düş
        handles = session.findObjectsSingle(AttributeVector.newPrivateKey(), MAX_OBJECT_LIST);
      }
    } catch (PKCS11Exception e) {
      throw new Pkcs11LibraryException(
          "C_FindObjects (private key) başarısız: " + e.getMessage(), e);
    }
    if (handles == null || handles.length == 0) {
      throw new CertificateLookupException("Kartta CKO_PRIVATE_KEY nesnesi yok.");
    }

    Long firstSignableMatch = null;
    Long firstAnyMatch = null;

    for (long handle : handles) {
      KeyAttrs ka = readPrivateKeyAttrs(handle);
      boolean idMatch = certIdBytes != null && Arrays.equals(certIdBytes, ka.id);
      boolean labelMatch = certLabel != null && certLabel.equals(ka.label);
      boolean keyTypeOk = expectedKeyType < 0 || expectedKeyType == ka.keyType;

      if (!(idMatch || labelMatch)) {
        continue;
      }
      if (firstAnyMatch == null && keyTypeOk) {
        firstAnyMatch = handle;
      }
      if (firstSignableMatch == null && keyTypeOk && ka.sign) {
        firstSignableMatch = handle;
      }
    }

    if (firstSignableMatch != null) {
      return firstSignableMatch;
    }
    if (firstAnyMatch != null) {
      log.warn(
          "CKA_SIGN=TRUE filtresi eşleşmedi; CKA_ID/CKA_LABEL eşleşen ilk private key kullanılıyor"
              + " (key_type uyumlu).");
      return firstAnyMatch;
    }
    // Cert ile eşleşen hiçbir private key yok: rastgele bir handle dönmek yerine hata fırlat.
    // Dual-key (SIGN0+SIGN1) kartlarda yanlış anahtarla imza üretme riski.
    throw new CertificateLookupException(
        "Sertifika ile eşleşen (CKA_ID/CKA_LABEL) imzalanabilir private key bulunamadı."
            + " Karttaki anahtar/sertifika eşlemini (CKA_ID) kontrol edin.");
  }

  private KeyAttrs readPrivateKeyAttrs(long handle) {
    KeyAttrs ka = new KeyAttrs();
    try {
      AttributeVector attrs =
          session.getAttrValues(handle, CKA_LABEL, CKA_ID, CKA_KEY_TYPE, CKA_SIGN);
      ka.label = trimToNull(attrs.label());
      ka.id = attrs.id();
      Long kt = attrs.keyType();
      ka.keyType = kt == null ? -1L : kt;
      Boolean sign = attrs.sign();
      ka.sign = sign != null && sign;
    } catch (PKCS11Exception e) {
      if (Pkcs11Errors.isSessionLoss(e)) {
        throw new Pkcs11LibraryException(
            "C_GetAttributeValue (private key) başarısız: " + e.getMessage(), e);
      }
      log.debug("Private key attr okuma hata (handle={}): {}", handle, e.getMessage());
    }
    return ka;
  }

  /**
   * Leaf sertifikadan başlayıp kartta bulunan üst sertifikalarla (subject == issuer ve imza
   * doğrulaması) zinciri kurar. SunPKCS11 {@code KeyStore.getCertificateChain} ile aynı davranış;
   * eksik halkalar {@link io.mersel.dss.agent.api.services.certificate.CertificateChainBuilder}
   * tarafından AIA ile tamamlanır.
   */
  static List<X509Certificate> buildTokenChain(X509Certificate leaf, List<CertEntry> pool) {
    List<X509Certificate> chain = new ArrayList<X509Certificate>();
    chain.add(leaf);
    X509Certificate cur = leaf;
    for (int depth = 0; depth < MAX_CHAIN_DEPTH; depth++) {
      if (cur.getIssuerX500Principal().equals(cur.getSubjectX500Principal())) {
        break; // self-signed kök
      }
      X509Certificate issuer = null;
      for (CertEntry candidate : pool) {
        X509Certificate c = candidate.certificate;
        if (chain.contains(c)
            || !c.getSubjectX500Principal().equals(cur.getIssuerX500Principal())) {
          continue;
        }
        try {
          cur.verify(c.getPublicKey());
          issuer = c;
          break;
        } catch (Exception ignore) {
          // aynı DN'li ama imzalamayan sertifika — sıradakine bak
        }
      }
      if (issuer == null) {
        break;
      }
      chain.add(issuer);
      cur = issuer;
    }
    return Collections.unmodifiableList(chain);
  }

  private static long expectedKeyType(X509Certificate cert) {
    if (cert == null) {
      return -1L;
    }
    String algo = cert.getPublicKey().getAlgorithm();
    if (algo == null) {
      return -1L;
    }
    String up = algo.toUpperCase(Locale.ROOT);
    if (up.contains("EC")) {
      return CKK_EC;
    }
    if (up.contains("RSA")) {
      return CKK_RSA;
    }
    return -1L;
  }

  private static boolean contains(long[] arr, long v) {
    for (long x : arr) {
      if (x == v) {
        return true;
      }
    }
    return false;
  }

  private static String trimToNull(String s) {
    if (s == null) {
      return null;
    }
    String t = s.trim();
    return t.isEmpty() ? null : t;
  }

  private static String toHex(byte[] data) {
    if (data == null || data.length == 0) {
      return null;
    }
    StringBuilder sb = new StringBuilder(data.length * 2);
    for (byte b : data) {
      sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
    }
    return sb.toString();
  }

  private static String sha1HexThumbprint(X509Certificate cert) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-1");
      return toHex(md.digest(cert.getEncoded()));
    } catch (Exception e) {
      return null;
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("IaikPkcs11Signer kapalı.");
    }
  }

  private static void requireLib(Path libraryPath) {
    if (libraryPath == null) {
      throw new IllegalArgumentException("libraryPath null olamaz.");
    }
  }

  /* ====================================================================== */
  /* Modül init                                                              */
  /* ====================================================================== */

  private static ModuleEntry moduleFor(Path libraryPath) {
    try {
      return openOrGetModule(libraryPath.toString());
    } catch (IOException ioe) {
      throw new Pkcs11LibraryException(
          "PKCS#11 kütüphanesi açılamadı (" + libraryPath + "): " + ioe.getMessage(), ioe);
    } catch (PKCS11Exception p11e) {
      throw new Pkcs11LibraryException(
          "PKCS#11 modülü initialize edilemedi (" + libraryPath + "): " + p11e.getMessage(), p11e);
    }
  }

  private static synchronized ModuleEntry openOrGetModule(String libPath)
      throws IOException, PKCS11Exception {
    ModuleEntry cached = MODULE_CACHE.get(libPath);
    if (cached != null) {
      return cached;
    }
    PKCS11Module module = PKCS11Module.getInstance(libPath);
    InitOutcome outcome = initializeIdempotent(module, FORCE_NULL_INIT_ARGS, libPath);
    ModuleEntry entry = new ModuleEntry(module, outcome.owned, outcome.singleThreaded);
    MODULE_CACHE.put(libPath, entry);
    return entry;
  }

  /**
   * Aynı PKCS#11 kütüphanesi için process içinde yalnızca <b>tek bir</b> {@code C_Initialize}
   * çağrısı yapılabilir (PKCS#11 v2.40 §11.4 — process-global state, ref-count yok). Agent artık
   * kartla yalnız bu sınıf üzerinden konuşur; yine de kütüphane aynı process'te başka bir bileşen
   * (ör. aynı JVM'de çalışan üçüncü parti kod) tarafından init edilmiş olabilir. Bu enum, {@code
   * CKR_CRYPTOKI_ALREADY_INITIALIZED}'in no-op olarak ele alındığı durumu ayırt eder.
   *
   * <ol>
   *   <li>{@link #FRESH} — bu çağrıda Cryptoki'yi <b>biz</b> başlattık, finalize sahipliği bizde.
   *   <li>{@link #SHARED} — kütüphane başka bir bileşen tarafından önceden init edilmiş; biz
   *       finalize çağırmamalıyız (paylaşımlı state korunur).
   * </ol>
   */
  enum InitOwnership {
    FRESH,
    SHARED
  }

  /**
   * Tek noktadan idempotent init: standart {@code module.initialize()} → ARGS_BAD'da NULL-args
   * fallback → her iki yolda da {@code CKR_CRYPTOKI_ALREADY_INITIALIZED}'i ölümcül hata değil "biz
   * init etmedik, paylaşımlı state'i kullanıyoruz" sinyali olarak işle.
   *
   * <h3>Karar matrisi</h3>
   *
   * <pre>
   *   forceNullInitArgs=true                 → NULL-args yolu     (singleThreaded=TRUE)
   *   module.initialize() OK                 → standart success   (singleThreaded=FALSE)
   *   module.initialize() ALREADY_INITIALIZED → SHARED no-op       (singleThreaded=FALSE)
   *   module.initialize() ARGS_BAD           → NULL-args fallback (singleThreaded=TRUE)
   *   NULL-args OK                           → FRESH success
   *   NULL-args ALREADY_INITIALIZED          → SHARED no-op
   *   diğer CKR_*                            → caller'a propagate
   * </pre>
   *
   * <p>NULL-args = PKCS#11 spec §5.4 gereği kütüphane thread-unsafe sayılır; kütüphane başına kilit
   * ({@link #execute}) zaten tüm çağrıları seri hale getirir.
   */
  private static InitOutcome initializeIdempotent(
      PKCS11Module module, boolean forceNullInitArgs, String libPath) throws PKCS11Exception {
    if (forceNullInitArgs) {
      log.info(
          "PKCS11_NULL_INIT_ARGS=true → standart C_Initialize denenmeden doğrudan NULL-args"
              + " yoluna gidiliyor (AKİS / TÜBİTAK uyumluluk modu, lib={}).",
          libPath);
      InitOwnership ownership = initializeWithNullArgs(module, libPath);
      return new InitOutcome(ownership == InitOwnership.FRESH, true /* singleThreaded */);
    }
    try {
      module.initialize();
      return new InitOutcome(true, false);
    } catch (PKCS11Exception e) {
      long code = e.getErrorCode();
      if (code == PKCS11Constants.CKR_CRYPTOKI_ALREADY_INITIALIZED) {
        log.info(
            "PKCS#11 modülü önceden initialize edilmiş ({}); paylaşımlı Cryptoki state"
                + " kullanılıyor. Finalize çağrılmayacak.",
            libPath);
        // Standart yol başarısız oldu ama Cryptoki canlı; xipki vendor behaviours / moduleInfo
        // henüz set edilmedi. Reflection ile populate edelim — yoksa vendor.conf eşleşmesi
        // yapılmayacak ve EC point fix gibi vendor-behaviour'lar sessizce devre dışı kalacak.
        try {
          populateModuleInfoAndVendor(module);
        } catch (Exception populateFail) {
          log.debug(
              "ALREADY_INITIALIZED sonrası moduleInfo populate başarısız (kritik değil): {}",
              populateFail.getMessage());
        }
        return new InitOutcome(false, false);
      }
      if (code == PKCS11Constants.CKR_ARGUMENTS_BAD) {
        // AKİS macOS / Linux sürücüsünün klasik bug'ı: standart
        // C_Initialize(CK_C_INITIALIZE_ARGS{flags=CKF_OS_LOCKING_OK}) reddedilir; yalnız
        // C_Initialize(NULL) kabul edilir.
        log.warn(
            "Standart C_Initialize CKR_ARGUMENTS_BAD ile reddedildi (genellikle TÜBİTAK AKİS"
                + " macOS/Linux sürücüsü, lib={}). NULL-args fallback deneniyor.",
            libPath);
        InitOwnership ownership = initializeWithNullArgs(module, libPath);
        return new InitOutcome(ownership == InitOwnership.FRESH, true /* singleThreaded */);
      }
      throw e;
    }
  }

  /**
   * xipki {@link PKCS11Module} private {@code pkcs11} alanını reflection ile alır; alttaki IAIK
   * {@code PKCS11Implementation.C_Initialize(null, true)} çağrısını doğrudan yapar. Ardından {@code
   * moduleInfo} ve {@code initVendor()} adımlarını best-effort reflection ile çalıştırır.
   *
   * @return {@link InitOwnership#FRESH} biz {@code C_Initialize}'i çağırıp başarıyla döndüğümüzde;
   *     {@link InitOwnership#SHARED} kütüphane zaten init edilmişse.
   * @throws PKCS11Exception ALREADY_INITIALIZED dışındaki herhangi bir CKR_* kodu için
   */
  private static InitOwnership initializeWithNullArgs(PKCS11Module module, String libPath)
      throws PKCS11Exception {
    Object pkcs11Impl;
    try {
      Field pkcs11Field = PKCS11Module.class.getDeclaredField("pkcs11");
      pkcs11Field.setAccessible(true);
      pkcs11Impl = pkcs11Field.get(module);
    } catch (ReflectiveOperationException reflectionFail) {
      throw new IllegalStateException(
          "ipkcs11wrapper NULL-init-args reflection setup başarısız (PKCS11Module.pkcs11"
              + " field okuma): "
              + reflectionFail.getMessage(),
          reflectionFail);
    }
    if (pkcs11Impl == null) {
      throw new IllegalStateException(
          "PKCS11Module.pkcs11 reflection alanı null döndü; ipkcs11wrapper sürümü beklenenden"
              + " farklı olabilir.");
    }

    InitOwnership ownership;
    try {
      Method cInit = pkcs11Impl.getClass().getMethod("C_Initialize", Object.class, boolean.class);
      try {
        // Object[] cast explicit — varargs ambiguity'den kaçınmak için.
        cInit.invoke(pkcs11Impl, new Object[] {null, Boolean.TRUE});
        ownership = InitOwnership.FRESH;
        log.info(
            "NULL-args C_Initialize başarılı (lib={}); Cryptoki state'i biz kurduk, finalize"
                + " sahipliği bizde, single-threaded modda çalışılacak (PKCS#11 §5.4).",
            libPath);
      } catch (InvocationTargetException ite) {
        ownership = classifyNativeInitFailure(ite.getCause(), libPath);
      } catch (ReflectiveOperationException reflectionFail) {
        throw new IllegalStateException(
            "ipkcs11wrapper C_Initialize reflection invoke başarısız: "
                + reflectionFail.getMessage(),
            reflectionFail);
      }
    } catch (PKCS11Exception | RuntimeException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new IllegalStateException(
          "ipkcs11wrapper NULL-init-args fallback yolu başarısız: " + ex.getMessage(), ex);
    }

    // ownership = FRESH veya SHARED — her iki vakada da xipki'nin moduleInfo + vendor
    // behaviours map'ini reflection ile populate ediyoruz.
    populateModuleInfoAndVendor(module);
    return ownership;
  }

  /**
   * NULL-args yolunda alttaki IAIK {@code C_Initialize}'in fırlattığı native hatayı yorumlar. Saf
   * bir error-code classifier; package-private görünürlük unit test ({@link
   * io.mersel.dss.agent.api.services.keystore.IaikPkcs11SignerInitTest}) için.
   *
   * <ul>
   *   <li>{@code CKR_CRYPTOKI_ALREADY_INITIALIZED} → {@link InitOwnership#SHARED} (no-op başarı).
   *   <li>Diğer {@code CKR_*} → high-level xipki {@link PKCS11Exception} olarak yeniden fırlat.
   *   <li>IAIK PKCS11Exception olmayan cause → {@link IllegalStateException}.
   * </ul>
   */
  static InitOwnership classifyNativeInitFailure(Throwable cause, String libPath)
      throws PKCS11Exception {
    if (cause instanceof iaik.pkcs.pkcs11.wrapper.PKCS11Exception) {
      long iaikCode = ((iaik.pkcs.pkcs11.wrapper.PKCS11Exception) cause).getErrorCode();
      if (iaikCode == PKCS11Constants.CKR_CRYPTOKI_ALREADY_INITIALIZED) {
        log.info(
            "NULL-args C_Initialize → CKR_CRYPTOKI_ALREADY_INITIALIZED (lib={}); paylaşımlı"
                + " Cryptoki state kullanılıyor, finalize çağrılmayacak.",
            libPath);
        return InitOwnership.SHARED;
      }
      throw new PKCS11Exception(iaikCode);
    }
    throw new IllegalStateException("Beklenmedik native C_Initialize hatası", cause);
  }

  /**
   * xipki {@link PKCS11Module#initialize()} başarılı olunca otomatik yapılan iki adımı reflection
   * ile dışarıdan tekrarlar: {@code C_GetInfo()} → {@code moduleInfo}, ardından {@code
   * initVendor()}. Best-effort: hata fırlatmaz.
   */
  private static void populateModuleInfoAndVendor(PKCS11Module module) {
    Object pkcs11Impl;
    try {
      Field pkcs11Field = PKCS11Module.class.getDeclaredField("pkcs11");
      pkcs11Field.setAccessible(true);
      pkcs11Impl = pkcs11Field.get(module);
      if (pkcs11Impl == null) {
        return;
      }
    } catch (ReflectiveOperationException reflectionFail) {
      log.debug(
          "moduleInfo populate: PKCS11Module.pkcs11 field okunamadı: {}",
          reflectionFail.getMessage());
      return;
    }

    try {
      Method cGetInfo = pkcs11Impl.getClass().getMethod("C_GetInfo");
      Object ckInfo = cGetInfo.invoke(pkcs11Impl);
      Class<?> ckInfoClass = Class.forName("iaik.pkcs.pkcs11.wrapper.CK_INFO");
      Class<?> moduleInfoClass = Class.forName("org.xipki.pkcs11.wrapper.ModuleInfo");
      Object moduleInfo = moduleInfoClass.getConstructor(ckInfoClass).newInstance(ckInfo);
      Field moduleInfoField = PKCS11Module.class.getDeclaredField("moduleInfo");
      moduleInfoField.setAccessible(true);
      moduleInfoField.set(module, moduleInfo);
    } catch (Exception e) {
      log.warn(
          "moduleInfo best-effort populate başarısız (vendor behaviours devre dışı kalabilir):"
              + " {}",
          e.toString());
    }
    try {
      Method initVendor = PKCS11Module.class.getDeclaredMethod("initVendor");
      initVendor.setAccessible(true);
      initVendor.invoke(module);
    } catch (Exception e) {
      log.warn("initVendor best-effort çağrı başarısız: {}", e.toString());
    }
  }

  /* ====================================================================== */
  /* Tanılama                                                                */
  /* ====================================================================== */

  /** Şu an açık (kapatılmamış) PKCS#11 oturumu sayısı — tüm kütüphaneler. Sağlıklıda 0. */
  public static int openSessionCount() {
    return OPEN_SESSIONS.get();
  }

  /**
   * Destek paketi ve {@code /smartcard/diagnostics} için PKCS#11 katmanı özeti: açık oturum sayısı
   * (boşta 0 olmalı), toplam açılan oturum, oturum kaybı / kurtarma / sürücü yeniden başlatma
   * sayaçları ve yüklü kütüphaneler.
   */
  public static Map<String, Object> diagnosticsSnapshot() {
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    m.put("backend", "iaik-pkcs11 (org.xipki:ipkcs11wrapper)");
    m.put("openSessions", OPEN_SESSIONS.get());
    m.put("sessionsOpenedTotal", SESSIONS_OPENED.get());
    m.put("sessionLossEvents", SESSION_LOSS_EVENTS.get());
    m.put("sessionLossRecovered", SESSION_LOSS_RECOVERED.get());
    m.put("sessionLossUnrecovered", SESSION_LOSS_UNRECOVERED.get());
    m.put("moduleResets", MODULE_RESETS.get());
    m.put("lastSessionLoss", lastSessionLoss);
    m.put("lockTimeoutSeconds", TimeUnit.MILLISECONDS.toSeconds(LOCK_TIMEOUT_MILLIS));
    List<Map<String, Object>> libs = new ArrayList<Map<String, Object>>();
    for (Map.Entry<String, ModuleEntry> e : MODULE_CACHE.entrySet()) {
      Map<String, Object> lib = new LinkedHashMap<String, Object>();
      lib.put("library", e.getKey());
      lib.put("ownedInit", e.getValue().owned);
      lib.put("nullInitArgs", e.getValue().singleThreaded);
      ReentrantLock lock = LIB_LOCKS.get(e.getKey());
      lib.put("busy", lock != null && lock.isLocked());
      lib.put("waiting", lock == null ? 0 : lock.getQueueLength());
      libs.add(lib);
    }
    m.put("libraries", libs);
    return m;
  }

  /* ----------------------------- value objects ---------------------------- */

  /** Native imza akışında seçilmiş cert + private key handle taşıyıcısı. */
  public static final class NativeSigningKey {
    private final X509Certificate certificate;
    private final List<X509Certificate> chain;
    private final long privateKeyHandle;
    private final long pkcs11KeyType;

    NativeSigningKey(
        X509Certificate certificate,
        List<X509Certificate> chain,
        long privateKeyHandle,
        long pkcs11KeyType) {
      this.certificate = certificate;
      this.chain = chain;
      this.privateKeyHandle = privateKeyHandle;
      this.pkcs11KeyType = pkcs11KeyType;
    }

    public X509Certificate getCertificate() {
      return certificate;
    }

    /** Leaf + kartta bulunan üst sertifikalar (leaf ilk). */
    public List<X509Certificate> getCertificateChain() {
      return chain;
    }

    public long getPrivateKeyHandle() {
      return privateKeyHandle;
    }

    public long getPkcs11KeyType() {
      return pkcs11KeyType;
    }

    public boolean isEc() {
      return pkcs11KeyType == CKK_EC;
    }

    public boolean isRsa() {
      return pkcs11KeyType == CKK_RSA;
    }
  }

  /** {@link #signData} sonucu: ham imza + kartın kullandığı mekanizma. */
  public static final class SignatureResult {
    private final byte[] signature;
    private final long mechanism;

    SignatureResult(byte[] signature, long mechanism) {
      this.signature = signature;
      this.mechanism = mechanism;
    }

    public byte[] getSignature() {
      return signature;
    }

    public long getMechanism() {
      return mechanism;
    }

    public String getMechanismName() {
      return mechanismName(mechanism);
    }
  }

  /** {@code C_GetTokenInfo} özeti (JSON dostu). Okunamayan sayaçlar {@code null}. */
  public static final class TokenDetails {
    private final String label;
    private final String manufacturerId;
    private final String model;
    private final String serialNumber;
    private final String firmwareVersion;
    private final String hardwareVersion;
    private final Long sessionCount;
    private final Long maxSessionCount;

    public TokenDetails(
        String label,
        String manufacturerId,
        String model,
        String serialNumber,
        String firmwareVersion,
        String hardwareVersion,
        Long sessionCount,
        Long maxSessionCount) {
      this.label = label;
      this.manufacturerId = manufacturerId;
      this.model = model;
      this.serialNumber = serialNumber;
      this.firmwareVersion = firmwareVersion;
      this.hardwareVersion = hardwareVersion;
      this.sessionCount = sessionCount;
      this.maxSessionCount = maxSessionCount;
    }

    static TokenDetails of(TokenInfo ti) {
      if (ti == null) {
        return null;
      }
      return new TokenDetails(
          trimToNull(ti.getLabel()),
          trimToNull(ti.getManufacturerID()),
          trimToNull(ti.getModel()),
          trimToNull(ti.getSerialNumber()),
          version(ti.getFirmwareVersion()),
          version(ti.getHardwareVersion()),
          counter(ti.getSessionCount()),
          counter(ti.getMaxSessionCount()));
    }

    private static String version(Version v) {
      if (v == null) {
        return null;
      }
      return (v.getMajor() & 0xFF) + "." + (v.getMinor() & 0xFF);
    }

    /**
     * {@code CK_UNAVAILABLE_INFORMATION} (~0, 32-bit sürücülerde 0xFFFFFFFF) ve {@code
     * CK_EFFECTIVELY_INFINITE} (0, yalnız max için anlamlı) → {@code null}.
     */
    private static Long counter(long v) {
      if (v < 0 || v == 0xFFFFFFFFL) {
        return null;
      }
      return v;
    }

    public String getLabel() {
      return label;
    }

    public String getManufacturerId() {
      return manufacturerId;
    }

    public String getModel() {
      return model;
    }

    public String getSerialNumber() {
      return serialNumber;
    }

    public String getFirmwareVersion() {
      return firmwareVersion;
    }

    public String getHardwareVersion() {
      return hardwareVersion;
    }

    public Long getSessionCount() {
      return sessionCount;
    }

    public Long getMaxSessionCount() {
      return maxSessionCount != null && maxSessionCount == 0L ? null : maxSessionCount;
    }
  }

  static final class CertEntry {
    final long handle;
    final String label;
    final byte[] idBytes;
    final String idHex;
    final X509Certificate certificate;

    CertEntry(
        long handle, String label, byte[] idBytes, String idHex, X509Certificate certificate) {
      this.handle = handle;
      this.label = label;
      this.idBytes = idBytes;
      this.idHex = idHex;
      this.certificate = certificate;
    }
  }

  private static final class KeyAttrs {
    String label;
    byte[] id;
    long keyType = -1L;
    boolean sign;
  }

  /** Lib path başına {@link PKCS11Module} cache değeri: sahiplik + init modu bilgisini taşır. */
  private static final class ModuleEntry {
    final PKCS11Module module;
    final boolean owned;
    final boolean singleThreaded;

    ModuleEntry(PKCS11Module module, boolean owned, boolean singleThreaded) {
      this.module = module;
      this.owned = owned;
      this.singleThreaded = singleThreaded;
    }
  }

  /** {@link #initializeIdempotent} sonucu. */
  private static final class InitOutcome {
    final boolean owned;
    final boolean singleThreaded;

    InitOutcome(boolean owned, boolean singleThreaded) {
      this.owned = owned;
      this.singleThreaded = singleThreaded;
    }
  }
}
