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

import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

import org.xipki.pkcs11.wrapper.PKCS11Constants;

import io.mersel.dss.agent.api.exceptions.Pkcs11AuthException;
import io.mersel.dss.agent.api.exceptions.Pkcs11LibraryException;

/**
 * PKCS#11 hatalarını cause zincirinden bulup PKCS#11 v2.40 §A "Return Values" tablosundaki {@code
 * CKR_xxx} sembolik koduna ve oradan yapısal agent exception'larına dönüştüren yardımcı.
 *
 * <p>Tanınan PKCS#11 exception tipleri:
 *
 * <ul>
 *   <li>{@code org.xipki.pkcs11.wrapper.PKCS11Exception} — agent'ın kullandığı IAIK / xipki
 *       wrapper'ı (sayısal {@code CKR} kodu taşır).
 *   <li>{@code iaik.pkcs.pkcs11.wrapper.PKCS11Exception} — alttaki IAIK JNI katmanı.
 *   <li>Adı {@code PKCS11Exception} olan ve mesajı {@code CKR_} ile başlayan herhangi bir sınıf
 *       (üçüncü parti sarmalayıcılar için savunmacı eşleşme).
 * </ul>
 *
 * <p>{@link #classify(Throwable)} bilinen kodları yapısal {@link Outcome} olarak döndürür;
 * bilinmeyen kodlar için {@code outcome.kind == Kind.UNKNOWN} olur. {@link #toException} bunu HTTP
 * katmanının anladığı exception'a çevirir; {@link #isSessionLoss} {@link
 * IaikPkcs11Signer#execute}'un otomatik kurtarma kararını verir.
 */
public final class Pkcs11Errors {

  /** Kart kilidi zamanında alınamadı (başka bir işlem kartı kullanıyor) — 503. */
  public static final String CARD_BUSY_CODE = "PKCS11_CARD_BUSY";

  /** PKCS#11 oturumu otomatik kurtarma denemelerine rağmen tekrar tekrar koptu — 503. */
  public static final String SESSION_LOST_CODE = "PKCS11_SESSION_LOST";

  /** Kartın oturum tablosu dolu ({@code CKR_SESSION_COUNT}) — 503. */
  public static final String SESSION_LIMIT_CODE = "PKCS11_SESSION_LIMIT";

  /** {@link Throwable#getCause} loop koruması için maksimum derinlik. */
  private static final int MAX_DEPTH = 16;

  private Pkcs11Errors() {
    /* utility */
  }

  /**
   * Bir PKCS#11 çağrısının hatasını ({@code C_Login}, {@code C_OpenSession}, ...) yapısal
   * exception'a çevirir: PIN hataları → {@link Pkcs11AuthException} (401/423), oturum kaybı →
   * {@code PKCS11_SESSION_LOST}, oturum tablosu dolu → {@code PKCS11_SESSION_LIMIT}, geri kalanı
   * {@code PKCS11_UNAVAILABLE} (CKR koduyla zenginleştirilmiş mesaj). Cause her durumda korunur;
   * {@link #isSessionLoss} sarılmış exception üzerinde de çalışır.
   *
   * @param operation mesajda görünen PKCS#11 çağrısı (ör. {@code "C_Login"})
   */
  public static RuntimeException toException(Throwable cause, String operation) {
    Outcome outcome = classify(cause);
    String op = operation == null ? "PKCS#11" : operation;
    switch (outcome.getKind()) {
      case PIN_INCORRECT:
      case PIN_LOCKED:
      case PIN_EXPIRED:
      case PIN_INVALID_FORMAT:
        return new Pkcs11AuthException(
            outcome.getErrorCode(),
            outcome.getMessage(),
            cause,
            outcome.getPkcs11Code(),
            outcome.isLocked(),
            outcome.getAttemptsRemainingHint());
      case DEVICE_REMOVED:
        // Kart fiziksel olarak çıkarıldı / sürücü hatası — auth değil, donanım sorunu.
        return new Pkcs11LibraryException(
            "PKCS#11 cihaz hatası (" + outcome.getPkcs11Code() + "): " + outcome.getMessage(),
            cause);
      case SESSION_BUSY:
        return new Pkcs11LibraryException(
            "PKCS#11 oturumu meşgul (" + outcome.getPkcs11Code() + "): " + outcome.getMessage(),
            cause);
      case SESSION_LOST:
      case SESSION_LIMIT:
        return new Pkcs11LibraryException(
            outcome.getErrorCode(),
            op + " başarısız (" + outcome.getPkcs11Code() + "): " + outcome.getMessage(),
            cause);
      case UNKNOWN:
      default:
        String suffix = outcome.getPkcs11Code() == null ? "" : " (" + outcome.getPkcs11Code() + ")";
        String msg =
            cause == null
                ? "bilinmeyen hata"
                : (cause.getMessage() == null
                    ? cause.getClass().getSimpleName()
                    : cause.getMessage());
        return new Pkcs11LibraryException(op + " başarısız: " + msg + suffix, cause);
    }
  }

  /**
   * Cause zincirinde PKCS#11 oturumunun kaybedildiğini gösteren bir kod var mı? {@link
   * IaikPkcs11Signer#execute} bu durumda iş birimini taze oturumla / sürücüyü yeniden başlatarak
   * tekrar dener. PIN hataları <b>asla</b> oturum kaybı sayılmaz (tekrar denemek kart kilit
   * sayacını harcar).
   *
   * <ul>
   *   <li>{@code CKR_SESSION_HANDLE_INVALID} / {@code CKR_SESSION_CLOSED} — oturum kart / sürücü
   *       tarafında düşürüldü (kart reset, başka uygulama, sürücü oturum tablosu).
   *   <li>{@code CKR_USER_NOT_LOGGED_IN} — başarılı login sonrası login state kayboldu.
   *   <li>{@code CKR_CRYPTOKI_NOT_INITIALIZED} — kütüphane process içinde finalize edilmiş.
   * </ul>
   */
  public static boolean isSessionLoss(Throwable t) {
    String ckr = extractCkrCode(t);
    return "CKR_SESSION_HANDLE_INVALID".equals(ckr)
        || "CKR_SESSION_CLOSED".equals(ckr)
        || "CKR_USER_NOT_LOGGED_IN".equals(ckr)
        || "CKR_CRYPTOKI_NOT_INITIALIZED".equals(ckr);
  }

  /**
   * {@link IaikPkcs11Signer#execute} tüm kurtarma denemelerini tükettiğinde kullanıcıya dönen hata.
   */
  static Pkcs11LibraryException sessionLost(String operation, Throwable last) {
    String ckr = extractCkrCode(last);
    return new Pkcs11LibraryException(
        SESSION_LOST_CODE,
        "Akıllı kartla PKCS#11 oturumu tekrar tekrar koptu ("
            + (ckr == null ? "oturum kaybı" : ckr)
            + ", işlem: "
            + operation
            + "). Agent oturumu yeniden açtı ve kart sürücüsünü yeniden başlattı ama işlem yine"
            + " tamamlanamadı. Kartı okuyucudan çıkarıp takın; sorun sürerse kartı aynı anda"
            + " kullanan başka bir uygulamayı (e-imza aracı, tarayıcı eklentisi) kapatın.",
        last);
  }

  /**
   * {@code throwable} ve cause zincirindeki ilk PKCS#11 exception'ının {@code CKR_xxx} sembolik
   * kodunu döndürür; yoksa null. Cycle koruması IdentityHashMap ile yapılır.
   */
  public static String extractCkrCode(Throwable throwable) {
    if (throwable == null) {
      return null;
    }
    Map<Throwable, Boolean> seen = new IdentityHashMap<Throwable, Boolean>();
    Throwable cur = throwable;
    int depth = 0;
    while (cur != null && depth < MAX_DEPTH) {
      if (seen.containsKey(cur)) {
        return null;
      }
      seen.put(cur, Boolean.TRUE);

      String code = ckrOf(cur);
      if (code != null) {
        return code;
      }
      cur = cur.getCause();
      depth++;
    }
    return null;
  }

  private static String ckrOf(Throwable t) {
    if (t instanceof org.xipki.pkcs11.wrapper.PKCS11Exception) {
      return PKCS11Constants.ckrCodeToName(
          ((org.xipki.pkcs11.wrapper.PKCS11Exception) t).getErrorCode());
    }
    if (t instanceof iaik.pkcs.pkcs11.wrapper.PKCS11Exception) {
      return PKCS11Constants.ckrCodeToName(
          ((iaik.pkcs.pkcs11.wrapper.PKCS11Exception) t).getErrorCode());
    }
    if ("PKCS11Exception".equals(t.getClass().getSimpleName())) {
      String msg = t.getMessage();
      if (msg != null) {
        // Bazı sarmalayıcılar "CKR_xxx (0x00000060)" döndürür; yalnız ilk token'ı al.
        String token = msg.trim();
        int sp = token.indexOf(' ');
        if (sp > 0) {
          token = token.substring(0, sp);
        }
        token = token.toUpperCase(Locale.ROOT);
        if (token.startsWith("CKR_")) {
          return token;
        }
      }
    }
    return null;
  }

  /**
   * Yakalanan exception'ı PKCS#11 spec'ine göre yapısal {@link Outcome}'a çevirir. Bilinmeyen
   * kodlar {@link Kind#UNKNOWN} olarak işaretlenir ve çağıran tarafa düşer (genelde {@code
   * PKCS11_UNAVAILABLE}).
   *
   * <p>Frontend uyumluluğu için ürettiğimiz {@code errorCode}'lar {@link
   * io.mersel.dss.agent.api.models.ErrorModel#code} alanında olduğu gibi yer alır.
   */
  public static Outcome classify(Throwable throwable) {
    String ckr = extractCkrCode(throwable);
    if (ckr == null) {
      return Outcome.unknown(null);
    }
    switch (ckr) {
      case "CKR_PIN_INCORRECT":
        return new Outcome(
            Kind.PIN_INCORRECT,
            "PKCS11_PIN_INCORRECT",
            ckr,
            false,
            null,
            "Girilen PIN yanlış. Dikkat: arka arkaya yanlış girişlerde kart kilitlenir.");
      case "CKR_PIN_LOCKED":
        return new Outcome(
            Kind.PIN_LOCKED,
            "PKCS11_PIN_LOCKED",
            ckr,
            true,
            "0",
            "Kart, art arda yanlış PIN girişleri nedeniyle kilitlendi. PUK ile sıfırlamanız gerekir.");
      case "CKR_PIN_EXPIRED":
        return new Outcome(
            Kind.PIN_EXPIRED,
            "PKCS11_PIN_EXPIRED",
            ckr,
            false,
            null,
            "Kartın PIN süresi dolmuş. Kart yöneticisinden / SIM merkezinden PIN'i yenilemelisiniz.");
      case "CKR_PIN_INVALID":
      case "CKR_PIN_LEN_RANGE":
        return new Outcome(
            Kind.PIN_INVALID_FORMAT,
            "PKCS11_PIN_INVALID_FORMAT",
            ckr,
            false,
            null,
            "PIN formatı geçersiz (uzunluk ya da içerik kart politikasına uymuyor).");
      case "CKR_USER_ALREADY_LOGGED_IN":
        return new Outcome(
            Kind.SESSION_BUSY,
            "PKCS11_SESSION_BUSY",
            ckr,
            false,
            null,
            "Karta zaten oturum açılmış. Diğer uygulamayı kapatıp tekrar deneyin.");
      case "CKR_SESSION_HANDLE_INVALID":
      case "CKR_SESSION_CLOSED":
      case "CKR_USER_NOT_LOGGED_IN":
      case "CKR_CRYPTOKI_NOT_INITIALIZED":
        return new Outcome(
            Kind.SESSION_LOST,
            SESSION_LOST_CODE,
            ckr,
            false,
            null,
            "Kartla PKCS#11 oturumu koptu. Kartı çıkarıp takın ve tekrar deneyin.");
      case "CKR_SESSION_COUNT":
        return new Outcome(
            Kind.SESSION_LIMIT,
            SESSION_LIMIT_CODE,
            ckr,
            false,
            null,
            "Kartın oturum tablosu dolu. Kartı kullanan diğer uygulamaları kapatın veya kartı"
                + " çıkarıp takın.");
      case "CKR_TOKEN_NOT_PRESENT":
      case "CKR_DEVICE_REMOVED":
      case "CKR_DEVICE_ERROR":
        return new Outcome(
            Kind.DEVICE_REMOVED,
            "SMARTCARD_REMOVED",
            ckr,
            false,
            null,
            "Akıllı kart okuyucudan çıkarıldı veya cihaz hatası oluştu. Kartı tekrar takın.");
      default:
        return Outcome.unknown(ckr);
    }
  }

  /** PKCS#11 hata kategorileri — controller / handler bu enum üzerinden HTTP status seçer. */
  public enum Kind {
    /** Yanlış PIN. Frontend retry önerebilir AMA kart-kilit sayacını da sayar. */
    PIN_INCORRECT,
    /** PIN kilitli. Frontend PIN alanını disable etmeli, PUK reset yönlendirmesi göstermeli. */
    PIN_LOCKED,
    /** PIN süresi dolmuş. Out-of-band reset gerekiyor. */
    PIN_EXPIRED,
    /** PIN format / uzunluk hatası. PIN bile harcanmadan reddedildi. */
    PIN_INVALID_FORMAT,
    /** Aynı slot'ta başka bir uygulama login durumda — concurrent kullanım. */
    SESSION_BUSY,
    /** Kart fiziksel olarak çekildi / sürücü hatası. */
    DEVICE_REMOVED,
    /** PKCS#11 oturumu kart / sürücü tarafında düşürüldü (otomatik kurtarma adayı). */
    SESSION_LOST,
    /** Kartın oturum tablosu dolu. */
    SESSION_LIMIT,
    /** PKCS11Exception bulundu ama bilinen tablo eşleşmedi. */
    UNKNOWN
  }

  /** {@link Pkcs11Errors#classify} dönüş tipi — değişmez (immutable). */
  public static final class Outcome {
    private final Kind kind;
    private final String errorCode;
    private final String pkcs11Code;
    private final boolean locked;
    private final String attemptsRemainingHint;
    private final String message;

    public Outcome(
        Kind kind,
        String errorCode,
        String pkcs11Code,
        boolean locked,
        String attemptsRemainingHint,
        String message) {
      this.kind = kind;
      this.errorCode = errorCode;
      this.pkcs11Code = pkcs11Code;
      this.locked = locked;
      this.attemptsRemainingHint = attemptsRemainingHint;
      this.message = message;
    }

    static Outcome unknown(String pkcs11Code) {
      return new Outcome(Kind.UNKNOWN, null, pkcs11Code, false, null, null);
    }

    public Kind getKind() {
      return kind;
    }

    /**
     * Wire-format error code, ör. {@code PKCS11_PIN_INCORRECT}. {@link Kind#UNKNOWN} için null —
     * çağıran fallback bir kod (genellikle {@code PKCS11_UNAVAILABLE}) atamalıdır.
     */
    public String getErrorCode() {
      return errorCode;
    }

    /** Orijinal PKCS#11 sembolik kodu, ör. {@code CKR_PIN_INCORRECT}. */
    public String getPkcs11Code() {
      return pkcs11Code;
    }

    public boolean isLocked() {
      return locked;
    }

    /**
     * Frontend için kullanıcı dostu deneme hakkı ipucu. Şu anda yalnız {@code "0"} (kilitli) döner.
     * PKCS#11 v2.20 {@code CKF_USER_PIN_FINAL_TRY} / {@code CKF_USER_PIN_COUNT_LOW} bayraklarını
     * okuyup {@code "1"} / {@code "low"} döndürmek için ileride {@code C_GetTokenInfo} entegrasyonu
     * eklenebilir.
     */
    public String getAttemptsRemainingHint() {
      return attemptsRemainingHint;
    }

    public String getMessage() {
      return message;
    }
  }
}
