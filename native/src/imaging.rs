//! Görsel işleme: küçük resim üretimi (Android Bitmap'e hazır RGBA).

use image::{ImageFormat, ImageReader};
use std::fs::File;
use std::io::BufReader;

struct Pix {
    w: u32,
    h: u32,
    rgba: Vec<u8>,
}

/// I1: JPEG için en çok bu kadar piksel (başlıkta beyan edilen w*h). Özel hazırlanmış/çok büyük (örn. 65535x65535) bir JPEG
/// çok GB ayırtıp Rust'ta ayırma hatası = ABORT yapar (`guard` yakalayamaz -> uygulama çöker). Aşılırsa `None` döner
/// ve Kotlin `BitmapFactory + inSampleSize` yolu devralır (güvenli, yalnızca biraz yavaş).
const MAX_JPEG_PIXELS: u64 = 100_000_000;
/// I2: PNG/WebP/BMP/GIF örneklemeden TAM çözüldüğü için daha düşük sınır (64 MP RGBA ~ 256 MB).
const MAX_GENERIC_PIXELS: u64 = 64_000_000;

/// Beyan edilen boyut bu biçim için fazla büyükse true (u64: u32*u32 taşmaz).
fn too_many_pixels(jpeg: bool, w: u32, h: u32) -> bool {
    let limit = if jpeg { MAX_JPEG_PIXELS } else { MAX_GENERIC_PIXELS };
    (w as u64) * (h as u64) > limit
}

/// EXIF yönü (1..8); okunamazsa 1.
fn orientation(path: &str) -> u32 {
    let f = match File::open(path) {
        Ok(f) => f,
        Err(_) => return 1,
    };
    let mut br = BufReader::new(f);
    match exif::Reader::new().read_from_container(&mut br) {
        Ok(ex) => ex
            .get_field(exif::Tag::Orientation, exif::In::PRIMARY)
            .and_then(|f| f.value.get_uint(0))
            .unwrap_or(1),
        Err(_) => 1,
    }
}

/// Kotlin `decodeImg` ile aynı örnekleme kuralı.
/// fit=true: en büyük kenar max_dim'i geçmesin. fit=false: en küçük kenar >= max_dim kalsın.
fn sample_factor(w: u32, h: u32, max_dim: u32, fit: bool) -> u32 {
    let max_dim = max_dim.max(1);
    let mut s = 1u32;
    if fit {
        while w.max(h) / s > max_dim {
            s *= 2;
        }
    } else {
        while w.min(h) / (s * 2) >= max_dim {
            s *= 2;
        }
    }
    s
}

fn decode_jpeg(path: &str, tw: u32, th: u32) -> Option<Pix> {
    let f = File::open(path).ok()?;
    let mut d = jpeg_decoder::Decoder::new(BufReader::with_capacity(128 * 1024, f));
    d.read_info().ok()?;
    let orig = d.info()?;
    // I1: image'ın boyut okuyucusu ile jpeg-decoder'ın başlık ayrıştırması farklı sonuç verebilir; burada da denetle
    if too_many_pixels(true, orig.width as u32, orig.height as u32) {
        return None;
    }
    if tw < orig.width as u32 || th < orig.height as u32 {
        // DCT ölçekleme (1/2, 1/4, 1/8): tam çözmekten çok daha hızlı.
        d.scale(tw.min(65535) as u16, th.min(65535) as u16).ok()?;
    }
    let pixels = d.decode().ok()?;
    let info = d.info()?;
    let (w, h) = (info.width as u32, info.height as u32);
    let n = w as usize * h as usize;
    let mut rgba = Vec::with_capacity(n * 4);
    match info.pixel_format {
        jpeg_decoder::PixelFormat::RGB24 => {
            if pixels.len() != n * 3 {
                return None;
            }
            for p in pixels.chunks_exact(3) {
                rgba.extend_from_slice(&[p[0], p[1], p[2], 255]);
            }
        }
        jpeg_decoder::PixelFormat::L8 => {
            if pixels.len() != n {
                return None;
            }
            for &g in &pixels {
                rgba.extend_from_slice(&[g, g, g, 255]);
            }
        }
        _ => return None, // CMYK / 16 bit: Kotlin (BitmapFactory) yolu devralır
    }
    Some(Pix { w, h, rgba })
}

fn decode_generic(path: &str) -> Option<Pix> {
    let img = ImageReader::open(path).ok()?.with_guessed_format().ok()?.decode().ok()?;
    let buf = img.into_rgba8();
    let (w, h) = buf.dimensions();
    Some(Pix { w, h, rgba: buf.into_raw() })
}

fn premultiply(p: &mut [u8]) {
    for px in p.chunks_exact_mut(4) {
        let a = px[3] as u32;
        if a != 255 {
            px[0] = ((px[0] as u32 * a + 127) / 255) as u8;
            px[1] = ((px[1] as u32 * a + 127) / 255) as u8;
            px[2] = ((px[2] as u32 * a + 127) / 255) as u8;
        }
    }
}

/// Alan ortalamalı (box) küçültme; kaliteli ve basit.
fn box_resize(src: &[u8], sw: u32, sh: u32, tw: u32, th: u32) -> Vec<u8> {
    let (sw, sh, tw, th) = (sw as usize, sh as usize, tw as usize, th as usize);
    let mut out = vec![0u8; tw * th * 4];
    let xr: Vec<(usize, usize)> = (0..tw)
        .map(|dx| {
            let x0 = dx * sw / tw;
            let x1 = (((dx + 1) * sw + tw - 1) / tw).max(x0 + 1).min(sw);
            (x0, x1)
        })
        .collect();
    for dy in 0..th {
        let y0 = dy * sh / th;
        let y1 = (((dy + 1) * sh + th - 1) / th).max(y0 + 1).min(sh);
        for dx in 0..tw {
            let (x0, x1) = xr[dx];
            let mut acc = [0u32; 4];
            for y in y0..y1 {
                for px in src[(y * sw + x0) * 4..(y * sw + x1) * 4].chunks_exact(4) {
                    acc[0] += px[0] as u32;
                    acc[1] += px[1] as u32;
                    acc[2] += px[2] as u32;
                    acc[3] += px[3] as u32;
                }
            }
            let cnt = ((y1 - y0) * (x1 - x0)) as u32;
            let o = (dy * tw + dx) * 4;
            for c in 0..4 {
                out[o + c] = ((acc[c] + cnt / 2) / cnt) as u8;
            }
        }
    }
    out
}

fn rotate_cw90(p: Pix) -> Pix {
    let (w, h) = (p.w as usize, p.h as usize);
    let (dw, dh) = (h, w);
    let mut out = vec![0u8; p.rgba.len()];
    for dy in 0..dh {
        for dx in 0..dw {
            let (sx, sy) = (dy, h - 1 - dx);
            let s = (sy * w + sx) * 4;
            let d = (dy * dw + dx) * 4;
            out[d..d + 4].copy_from_slice(&p.rgba[s..s + 4]);
        }
    }
    Pix { w: dw as u32, h: dh as u32, rgba: out }
}

fn rotate_ccw90(p: Pix) -> Pix {
    let (w, h) = (p.w as usize, p.h as usize);
    let (dw, dh) = (h, w);
    let mut out = vec![0u8; p.rgba.len()];
    for dy in 0..dh {
        for dx in 0..dw {
            let (sx, sy) = (w - 1 - dy, dx);
            let s = (sy * w + sx) * 4;
            let d = (dy * dw + dx) * 4;
            out[d..d + 4].copy_from_slice(&p.rgba[s..s + 4]);
        }
    }
    Pix { w: dw as u32, h: dh as u32, rgba: out }
}

fn rotate_180(mut p: Pix) -> Pix {
    let n = p.rgba.len() / 4;
    for i in 0..n / 2 {
        let j = n - 1 - i;
        for c in 0..4 {
            p.rgba.swap(i * 4 + c, j * 4 + c);
        }
    }
    p
}

/// Android Bitmap için: [w:i32 LE][h:i32 LE] + premultiplied RGBA. Desteklenmeyen biçimde None (Kotlin yedeği çalışır).
pub fn decode_for_android(path: &str, max_dim: u32, fit: bool) -> Option<Vec<u8>> {
    let reader = ImageReader::open(path).ok()?.with_guessed_format().ok()?;
    let fmt = reader.format()?;
    let (w, h) = reader.into_dimensions().ok()?;
    if w == 0 || h == 0 {
        return None;
    }
    // I1 + I2: çözmeden ÖNCE boyut sınırı (ayırma ABORT'u / düşük bellekli cihazda LMK öldürmesi); Kotlin yedeği devralır
    if too_many_pixels(fmt == ImageFormat::Jpeg, w, h) {
        return None;
    }
    let s = sample_factor(w, h, max_dim, fit);
    let (tw, th) = ((w + s - 1) / s, (h + s - 1) / s);

    let mut pix = if fmt == ImageFormat::Jpeg { decode_jpeg(path, tw, th)? } else { decode_generic(path)? };
    premultiply(&mut pix.rgba);
    if s > 1 && (pix.w > tw || pix.h > th) {
        let (nw, nh) = (tw.min(pix.w), th.min(pix.h));
        pix = Pix { rgba: box_resize(&pix.rgba, pix.w, pix.h, nw, nh), w: nw, h: nh };
    }
    // Kotlin yalnızca 90/180/270 döndürmelerini uyguluyordu; aynısı.
    pix = match orientation(path) {
        6 => rotate_cw90(pix),
        3 => rotate_180(pix),
        8 => rotate_ccw90(pix),
        _ => pix,
    };

    let mut out = Vec::with_capacity(8 + pix.rgba.len());
    out.extend_from_slice(&(pix.w as i32).to_le_bytes());
    out.extend_from_slice(&(pix.h as i32).to_le_bytes());
    out.extend_from_slice(&pix.rgba);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pixel_limits() {
        // JPEG: 100 MP'ye kadar serbest (10000x10000 = tam sınır), üstü reddedilir
        assert!(!too_many_pixels(true, 10_000, 10_000));
        assert!(too_many_pixels(true, 10_000, 10_001));
        assert!(too_many_pixels(true, 65_535, 65_535));
        // PNG/WebP/BMP/GIF: 64 MP
        assert!(!too_many_pixels(false, 8_000, 8_000));
        assert!(too_many_pixels(false, 8_000, 8_001));
        // u32 taşması yok: u32::MAX x u32::MAX
        assert!(too_many_pixels(false, u32::MAX, u32::MAX));
        assert!(too_many_pixels(true, u32::MAX, 2));
    }

    #[test]
    fn typical_photos_still_use_rust_path() {
        // 12 MP, 50 MP (JPEG) ve 4K PNG ekran görüntüsü sınırın altında kalmalı
        assert!(!too_many_pixels(true, 4_000, 3_000));
        assert!(!too_many_pixels(true, 8_160, 6_120));
        assert!(!too_many_pixels(false, 3_840, 2_160));
    }

    #[test]
    fn missing_file_is_none() {
        assert!(decode_for_android("/nonexistent/x.jpg", 360, false).is_none());
    }
}
