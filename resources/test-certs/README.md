# `resources/test-certs/` — Kamu SM test sertifikaları

Bu dizin, Kamu Sertifikasyon Merkezi (Kamu SM) test ortamında **publicly
published** mali mühür test sertifikalarını barındırır. Repo'ya commit edilirler
çünkü test suite'i bunlara bağımlıdır.

> Üretim mali mühür PFX'i bu repo'ya **asla** girmez — production'da
> HSM/PKCS#11 üzerinden referans alınır. Burada bulunan PFX'ler test
> dünyasında public olarak yayımlanmış sertifikalardır; şifreleri dosya
> adının son segmentinde **bilerek açıkta** tutulur.

## Naming convention

```
{kurum}_{algo}@{domain}_{password}.pfx
```

- `kurum` — `testkurum02`, `testkurum03`, `testkurum17`
- `algo` — `ec384`
- `domain` — Kamu SM ZIP'inde geçen sahiplik adı (`test.com.tr`, `test.gov.tr`)
- `password` — PKCS#12 password (son `_` ile başlayan segment)

Alias her PFX için sabit: `"1"` (`PfxTestKey.DEFAULT_ALIAS`).

## Mevcut envanter

| Dosya | Algoritma | Son geçerlilik | Notlar |
|-------|-----------|----------------|--------|
| `testkurum02_ec384@test.com.tr_825095.pfx`   | EC-P384  | 2028-05-14 | SHA-384/ECDSA için |
| `testkurum03_ec384@test.com.tr_540425.pfx`   | EC-P384  | 2028-05-14 | SHA-384/ECDSA için |
| `testkurum17_ec384@test.gov.tr_328829.pfx`   | EC-P384  | 2028-05-20 | SHA-384/ECDSA için; numarası 11 haneli (`12345678917`) |

RSA için repo'da PFX yoktur: Kamu SM RSA test sertifikası yayımlamayı bıraktı.
RSA imza yolu `PfxTestKey.GENERATED_RSA2048` ile sınanır; `GeneratedRsaPfx` bu
PFX'i test sırasında geçici dizinde üretir.

## Kaynak

PFX'ler `/Users/erdembas/mersel-dss-server-signer-java/resources/test-certs/`
deposundan kopyalanmıştır. Yeni sertifika türleri (revoked/expired/suspended)
gerekirse aynı kaynaktan eklenebilir — bkz. o repo'daki README.

## Şifrenin dosya adında olmasının nedeni

`PfxTestKey` enum constructor'ı dosya adının son `_` segmentinden PKCS#12
şifresini parse eder (yani enum'a şifre **yazmaz**). Bu yaklaşım yeni PFX
eklemek için kod değişikliği gerektirmez ve test sertifikaları zaten public
olduğu için güvenlik gerekçesi yoktur.
