# GrapheneOS Camera + Rust ISP Engine (Samsung Galaxy S25 Ultra Optimized)

> **Cihaz Optimizasyonu:** Bu sürüm özellikle **Samsung Galaxy S25 Ultra** (Qualcomm Snapdragon 8 Elite / Oryon `arm64-v8a` mimarisi, donanım seviyesi **NEON + FP16** SIMD komut setleri ve S25 Ultra kamera sensör/CFA profilleri) için optimize edilmiştir.

Bu proje, **GrapheneOS/Camera** uygulamasının gizlilik ve güvenlik mimarisini korurken, üreticinin kapalı kaynak görüntü işleme (ISP) müdahalelerini devre dışı bırakıp ham sensör verisini (`RAW_SENSOR`) sıfırdan **Rust** ile yazılmış doğrusal bir ISP çekirdeği (`libisp_core.so`) üzerinden işleyen hibrit bir kamera çatalıdır (fork).

---

## Samsung Galaxy S25 Ultra Optimizasyonları

* **Snapdragon 8 Elite (`arm64-v8a` NEON + FP16) Derleme:** Yerel Rust ISP çekirdeği (`libisp_core.so`), S25 Ultra işlemcisinin `NEON` ve `FP16` (yarım duyarlıklı kayan nokta) vektör birimlerini doğrudan kullanacak şekilde derlenmiştir.
* **Çok Çekirdekli Paralel İşleme (`rayon`):** Yüksek çözünürlüklü sensör kareleri tüm CPU çekirdeklerine satır bazlı dağıtılır.
* **S25 Ultra Kamera Donanım Profili (`CameraHardwareDiagnostics`):** Mantıksal ve fiziksel arka kameraların odak uzaklıkları, Bayer dizilimi (`CFA`), siyah/beyaz eşik değerleri (`BlackLevelPattern`, `WhiteLevel`) ve renk kalibrasyon matrisleri (`SENSOR_COLOR_TRANSFORM1`) doğrudan donanımdan okunur.
* **Samsung Aşırı Keskinleştirme (Oversharpening) Bypass:** Camera2 oturumunda `EDGE_MODE_OFF` ve `NOISE_REDUCTION_MODE_OFF` zorlanarak Samsung stok kameranın yapay keskinleştirme ve suluboya efektleri tamamen devre dışı bırakılır.

---

## Orijinal GrapheneOS Camera ile Teknik Farklar

| Özellik / Katman | Orijinal GrapheneOS Camera | GrapheneOS Camera + Rust ISP Fork (S25 Ultra) |
| :--- | :--- | :--- |
| **Kamera API Mimarisi** | Yalnızca **CameraX** (Üretici/Qualcomm kapalı kaynak ISP hattını kullanır). | **Hibrit Mimari:** Standart çekimler için CameraX + `RAW_SENSOR` yakalama için düşük seviyeli **Camera2 API** (`Camera2RawCaptureController`). |
| **Görüntü İşleme (ISP)** | Üretici donanım ISP'si (agresif yapay keskinleştirme, aşırı gürültü silme ve ton sıkıştırma). | **Sıfırdan Rust ISP Çekirdeği (`libisp_core.so`):** Donanım keskinleştirmesini ve gürültü müdahalesini kapatıp ham 10/12-bit Bayer verisini kendi işler. |
| **Bellek Yönetimi** | Standart JVM / CameraX tampon yönetimi. | **Zero-Copy JNI + Havuzlama:** `DirectByteBuffer` üzerinden kopyalamasız bellek erişimi ve GC duraksamalarını önleyen `DirectBufferPool`. |
| **Demosaicing (Renk Çözme)** | Üretici kapalı algoritması. | **Malvar-He-Cutler (MHC)** gradyan duyarlı yüksek kaliteli Bayer interpolasyonu (`RGGB`, `GRBG`, `GBRG`, `BGGR` destekli). |
| **Gürültü Azaltma (Denoise)** | İnce dokuları silen agresif çok kareli birleştirme. | **YCbCr Kenar Korumalı (Edge-Preserving) Bilateral Filtre:** Parlaklık (Luma) detaylarını korurken yalnızca renk (Chroma) gürültüsünü temizler. |
| **Dinamik Aralık & Renk** | Üretici kontrast eğrisi ve yapay doygunluk. | **ACES Filmic Tone Mapping** + 33x33x33 boyutlu **3D Tetrahedral LUT** renk derecelendirme + sensör matrisi (`CCM`). |
| **Çıktı Formatları** | Standart sıkıştırılmış JPEG / MP4. | **%98 Kalite Doğal JPEG** + isteğe bağlı sıkıştırılmamış ham **Adobe DNG (`DngCreator`)**. |
| **Gizlilik & EXIF** | Konum, cihaz modeli ve seri numarası temizliği. | **Aynen Korundu:** Ağ izni yok; üretilen JPEG ve DNG dosyalarından GPS, seri numarası ve parmak izi EXIF etiketleri otomatik silinir. |

---

## Mimari Bileşenler

1. **Yerel Rust ISP Çekirdeği (`isp_core` v0.3.0 → `libisp_core.so`):**
   * `blc_bpc.rs`: Siyah seviye normalizasyonu, lens kenar kararması telafisi (LSC) ve ölü piksel onarımı (BPC).
   * `demosaic.rs`: Gradyan duyarlı MHC renk interpolasyonu.
   * `color.rs`: Sensör beyaz dengesi kazanımları (`RggbChannelVector`) veya Gray-World AWB + CCM matris kalibrasyonu.
   * `denoise.rs`: YCbCr uzayında kenar korumalı bilateral gürültü temizleme.
   * `tonemap.rs` & `lut.rs`: ACES Filmic ton haritalama ve 33³ tetrahedral 3D LUT.
2. **Android / Kotlin Köprü Katmanı (`app.grapheneos.camera.isp`):**
   * `CameraHardwareDiagnostics.kt`, `Camera2RawCaptureController.kt`, `HybridCameraModeManager.kt`, `NaturalRawMediaSaver.kt`, `DirectBufferPool.kt`, `NativeIspBridge.kt`.

---

## Faz 4 UI Kontrolleri (Natural RAW Modu)
* **RAW ISP Geçiş Düğmesi:** Ana kamera ekranının sağ üst köşesindeki altın renkli **RAW ISP** düğmesiyle tek dokunuşta Rust ISP motoruna geçiş yapılır; **← AUTO** düğmesiyle GrapheneOS CameraX moduna dönülür.
* **Canlı EV Pozlama Kontrolü:** `-2.0 EV` ile `+2.0 EV` arasında `0.1 EV` adımlarla doğrusal pozlama telafisi.
* **YCbCr Kenar Korumalı Denoise Kaydırıcısı:** `0.00` (tam ham doku) ile `1.00` arasında gürültü azaltma kontrolü.
* **DNG & 3D LUT Anahtarları:** Tek dokunuşla eşzamanlı sıkıştırılmamış **Adobe DNG** kaydı ve **33³ Tetrahedral 3D LUT** renk derecelendirmesini açıp kapatma.
