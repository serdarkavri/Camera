# GrapheneOS Camera + Rust ISP Engine (S25 Ultra Fork)

Bu proje, **GrapheneOS/Camera** uygulamasının gizlilik ve güvenlik mimarisini korurken, üreticinin kapalı kaynak görüntü işleme (ISP) müdahalelerini devre dışı bırakıp ham sensör verisini (`RAW_SENSOR`) sıfırdan **Rust** ile yazılmış doğrusal bir ISP çekirdeği (`libisp_core.so`) üzerinden işleyen hibrit bir kamera çatalıdır (fork).

---

## Orijinal GrapheneOS Camera ile Teknik Farklar

| Özellik / Katman | Orijinal GrapheneOS Camera | GrapheneOS Camera + Rust ISP Fork |
| :--- | :--- | :--- |
| **Kamera API Mimarisi** | Yalnızca **CameraX** (Üretici/Qualcomm kapalı kaynak ISP hattını kullanır). | **Hibrit Mimari:** Standart çekimler için CameraX + `RAW_SENSOR` yakalama için düşük seviyeli **Camera2 API** (`Camera2RawCaptureController`). |
| **Görüntü İşleme (ISP)** | Üretici donanım ISP'si (agresif yapay keskinleştirme, aşırı gürültü silme ve ton sıkıştırma). | **Sıfırdan Rust ISP Çekirdeği (`libisp_core.so`):** Donanım keskinleştirmesini (`EDGE_MODE_OFF`) ve gürültü müdahalesini (`NOISE_REDUCTION_MODE_OFF`) kapatıp ham 10/12-bit Bayer verisini kendi işler. |
| **Bellek Yönetimi** | Standart JVM / CameraX tampon yönetimi. | **Zero-Copy JNI + Havuzlama:** `DirectByteBuffer` üzerinden kopyalamasız bellek erişimi ve GC duraksamalarını önleyen `DirectBufferPool`. |
| **Demosaicing (Renk Çözme)** | Üretici kapalı algoritması. | **Malvar-He-Cutler (MHC)** gradyan duyarlı yüksek kaliteli Bayer interpolasyonu (`RGGB`, `GRBG`, `GBRG`, `BGGR` destekli). |
| **Gürültü Azaltma (Denoise)** | İnce dokuları silen agresif çok kareli birleştirme. | **YCbCr Kenar Korumalı (Edge-Preserving) Bilateral Filtre:** Parlaklık (Luma) detaylarını korurken yalnızca renk (Chroma) gürültüsünü temizler. |
| **Dinamik Aralık & Renk** | Üretici kontrast eğrisi ve yapay doygunluk. | **ACES Filmic Tone Mapping** + 33x33x33 boyutlu **3D Tetrahedral LUT** renk derecelendirme + sensör matrisi (`CCM`). |
| **Çıktı Formatları** | Standart sıkıştırılmış JPEG / MP4. | **%98 Kalite Doğal JPEG** + isteğe bağlı sıkıştırılmamış ham **Adobe DNG (`DngCreator`)**. |
| **Gizlilik & EXIF** | Konum, cihaz modeli ve seri numarası temizliği. | **Aynen Korundu:** Ağ izni yok; üretilen JPEG ve DNG dosyalarından GPS, seri numarası ve parmak izi EXIF etiketleri otomatik silinir. |
| **CPU Optimizasyonu** | Genel Android Java/Kotlin bayt kodu. | **`arm64-v8a` Native Derleme:** `rayon` ile çok çekirdekli paralelleştirme + ARM **NEON** ve **FP16** komut seti optimizasyonu. |

---

## Mimari Bileşenler

### 1. Yerel Rust ISP Çekirdeği (`isp_core` v0.3.0 → `libisp_core.so`)
* **BLC, LSC ve BPC (`blc_bpc.rs`):** Sensör siyah seviye (`BlackLevelPattern`) normalizasyonu, lens kenar kararması telafisi (Lens Shading Correction) ve ölü/sıcak piksel onarımı (Bad Pixel Correction).
* **Beyaz Dengesi ve Renk Matrisi (`color.rs`):** `TotalCaptureResult` içinden okunan sensör kazanımlarını veya Gri-Dünya (Gray-World) AWB tahminini uygular ve sensörün kendi renk dönüşüm matrisiyle (`SENSOR_COLOR_TRANSFORM1`) kalibre eder.
* **Doğrudan Çıkış Yazımı (`process_raw_frame_into`):** Ara bellek tahsisi yapmadan RGBA piksellerini doğrudan Java'nın `DirectByteBuffer` adresine yazar.

### 2. Android / Kotlin Köprü Katmanı (`app.grapheneos.camera.isp`)
* **`CameraHardwareDiagnostics.kt`:** Cihazdaki mantıksal ve fiziksel alt kameraları tarayarak `RAW_SENSOR` desteğini, CFA dizilimini ve beyaz/siyah eşik değerlerini otomatik çıkarır.
* **`Camera2RawCaptureController.kt`:** `ImageFormat.RAW_SENSOR` üzerinden ham sensör karesi yakalar ve sıfır kopyalama ile Rust ISP motoruna aktarır.
* **`HybridCameraModeManager.kt`:** GrapheneOS'un CameraX oturumu ile Camera2 RAW oturumu arasında çakışmasız geçiş yönetir.
* **`NaturalRawMediaSaver.kt`:** İşlenen kareyi `DCIM/Camera` altına EXIF verileri arındırılmış biçimde JPEG ve isteğe bağlı DNG olarak kaydeder.
