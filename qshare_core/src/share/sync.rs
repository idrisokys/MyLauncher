//! Klasör eşitleme istemcisi: Link (`.url`/`.txt`) ya da Download (her dosya) klasörünü karşı cihazla eşitler.
//!
//! Düzen (mod yok):
//! * Her cihaz yalnızca KENDİ dosyalarını gönderir; karşı cihazda bu dosyalar **bu cihazın adını taşıyan klasöre** (`<ad>/…`) yazılır.
//! * Karşı cihazın dosyaları da bu cihazda **onun adını taşıyan klasöre** gelir. Bu cihazda silinen öğe, karşı cihazdaki bu cihaz adlı klasörden de silinir; karşı cihazın silmeleri bu cihazı etkilemez. Cihazın KENDİ dosyalarına asla dokunulmaz.
//! * Yalnızca yeni ya da değişmiş dosyalar aktarılır (boyut ve değiştirilme zamanı karşılaştırılır).
//! * Cihaz klasörleri `.qs-device` işareti taşır; yerel tarama ve manifesto bu klasörleri atlar, böylece başka cihazdan
//!   gelen kopyalar tekrar yayılmaz.
//!
//! Hız tasarımı:
//! 1. Yerel taramalar ile karşı manifesto indirmeleri aynı anda yapılır.
//! 2. Önce tam bir **plan** çıkarılır (gönder / al / klasör aç), sonra toplu yürütülür.
//! 3. Karşı cihaz protokol 2 destekliyorsa (`X-Plan-Proto: 2`) dosyalar ~8 MiB / 512 dosyalık paketlere
//!    bölünüp en çok 4 paralel bağlantıda tek akışla gider/gelir (`bundle`); desteklemiyorsa (Android)
//!    dosya başına isteklere paralel olarak geri dönülür.
//!
//! Tel protokolü: karşıdaki cihaz klasörü `X-Sub: <kodlanmış ad>` başlığıyla seçilir. `GET /m` yanıtındaki `X-Sub: 1`
//! karşı cihazın bu düzeni bildiğini gösterir (bilmeyen eski sürüm notları kök klasöre yazardı; bu yüzden reddedilir).

use super::bundle;
use super::client::Conn;
use super::proto::*;
use crate::unicode::nfc;
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufWriter, Write};
use std::path::{Path, PathBuf};

/// Eşitlemede aynı anda açık bağlantı sayısı.
const WORKERS: usize = 4;
const CHUNK_BYTES: i64 = 8 << 20;
const CHUNK_FILES: usize = 512;

/// Cihaz klasörünün içindeki işaret dosyası: bu klasör başka bir cihazdan gelen kopyadır, yeniden yayılmaz.
pub const DEV_MARK: &str = ".qs-device";

#[derive(Clone, Debug)]
pub struct Item {
    pub rel: String,
    pub dir: bool,
    pub size: i64,
    pub mtime: i64,
}

#[derive(Clone, Debug)]
pub struct Peer {
    pub name: String,
    /// `ip:port`
    pub addr: String,
}

#[derive(Default, Debug)]
pub struct Outcome {
    pub peers: u32,
    pub sent: u32,
    pub got: u32,
    /// Aynalama sırasında silinen öğe sayısı (iki yönde toplam)
    pub removed: u32,
    pub errors: Vec<String>,
    pub error: Option<String>,
}

impl Outcome {
    /// Panelde gösterilen özet.
    pub fn message(&self) -> String {
        if let Some(e) = &self.error {
            return l(&format!("Eşitleme hatası: {e}"), &format!("Sync error: {e}"));
        }
        if self.peers == 0 {
            return self.errors.first().cloned().unwrap_or_else(|| l("Açık cihaz bulunamadı", "No open device found"));
        }
        let (p, s, g, r) = (self.peers, self.sent, self.got, self.removed);
        let base = l(
            &format!("Eşitlendi: {p} cihaz, {s} gönderildi, {g} alındı, {r} silindi"),
            &format!("Synced: {p} device(s), {s} sent, {g} received, {r} removed"),
        );
        match self.errors.first() {
            Some(e) => format!("{base}\n{e}"),
            None => base,
        }
    }
}

/// Eşitlemenin çalıştığı klasör ve kuralları.
/// * Link (`dl == false`): `<ana dizin>/Link`, yalnızca `.url`/`.txt`.
/// * Download (`dl == true`): İndirilenler, gizli/geçici olmayan her dosya; istekler `X-Root: dl` taşır.
/// * `skip_hidden_dirs`: `.` ile başlayan klasörler taranmaz. macOS Plan: her zaman; Android: yalnızca Download.
#[derive(Clone, Debug)]
pub struct Scope {
    pub root: PathBuf,
    pub dl: bool,
    pub skip_hidden_dirs: bool,
}

impl Scope {
    /// macOS Plan'ın Link kapsamı: yalnızca `.url`/`.txt`, gizli klasörler atlanır.
    pub fn link(root: impl Into<PathBuf>) -> Scope {
        Scope { root: root.into(), dl: false, skip_hidden_dirs: true }
    }

    pub fn resolve(&self, rel: &str, dir: bool) -> Option<PathBuf> {
        resolve_scoped(rel, &self.root, dir, self.dl)
    }

    /// Aynı kuralları koruyan, kökü `alt` cihaz klasörü olan kapsam.
    pub fn sub(&self, alt: &str) -> Scope {
        Scope { root: self.root.join(alt), ..self.clone() }
    }

    /// Karşı cihaza giden isteklere eklenen başlık satırları: `X-Root` (Download) ve `X-Sub` (karşıdaki cihaz klasörü).
    pub fn hdr(&self, sub: Option<&str>) -> String {
        let mut h = String::new();
        if self.dl {
            h.push_str("X-Root: dl\r\n");
        }
        if let Some(s) = sub {
            h.push_str(&format!("X-Sub: {}\r\n", enc(s)));
        }
        h
    }
}

/// Cihaz adından klasör adı: tek bir güvenli yol bölümü (yol ayırıcıları, `..`, geçersiz karakterler temizlenir; NFC).
/// İki uç da aynı işlevi kullanır, böylece aynı ad aynı klasöre çıkar.
pub fn dev_dir(name: &str) -> String {
    nfc(clean_name(name.trim()).trim())
}

/// Cihaz klasörünü (ve içindeki `.qs-device` işaretini) hazırlar.
/// Y4: aynı adlı, işaretsiz ve içinde (gizli olmayan) öğe bulunan BİR KLASÖR zaten varsa (örn. kullanıcının kendi klasörü bir
/// cihaz adıyla aynı) işaretlenmez ve hata döner; yoksa o klasör sonraki eşitlemelerde "karşı cihaz kopyası" sayılıp içindeki
/// kullanıcı dosyaları silinebilirdi.
pub fn ensure_dev_dir(dir: &Path) -> io::Result<()> {
    let mark = dir.join(DEV_MARK);
    if !mark.exists() && dir.is_dir() && has_visible_entries(dir) {
        return Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            l(
                "aynı adlı bir klasör zaten var (cihaz klasörü değil); klasörü yeniden adlandırın ya da taşıyın",
                "a folder with this name already exists (not a device folder); rename or move that folder",
            ),
        ));
    }
    fs::create_dir_all(dir)?;
    if !mark.exists() {
        fs::write(mark, b"")?;
    }
    Ok(())
}

/// Klasörde adı `.` ile başlamayan en az bir öğe var mı (okunamazsa true: temkinli).
fn has_visible_entries(dir: &Path) -> bool {
    match fs::read_dir(dir) {
        Ok(rd) => rd.flatten().any(|e| !e.file_name().to_string_lossy().starts_with('.')),
        Err(_) => true,
    }
}

/// Karşı taraf zamanı saniye olarak bildirirse (1e11'den küçük) milisaniyeye çevirir.
pub fn ms(t: i64) -> i64 {
    if t > 0 && t < 100_000_000_000 { t * 1000 } else { t }
}

// ---------- Yerel ağaç ----------

/// Bu cihazın KENDİ ağacı: göreli yol → öğe (yollar NFC; iki platformda aynı yazım). Gizli klasörler `skip_hidden_dirs`'e göre,
/// başka cihazlardan alınan kopyalar (içinde `.qs-device` olan klasörler) her zaman atlanır.
pub fn local(sc: &Scope) -> HashMap<String, Item> {
    let mut out = HashMap::new();
    walk(&sc.root, "", 0, sc, &mut out, &mut true);
    out
}

/// Y3: `local` ile aynı, ama taramada bir klasör OKUNAMADIYSA (izin, depolama hazır değil, G/Ç hatası) `None` döner.
/// Eksik bir yerel ağaç `plan_prune`'a verilirse karşıdaki kopyaların bir kısmı/tamamı silinirdi. Klasörün hiç var olmaması
/// (NotFound) hata değil, boş ağaçtır (ilk eşitleme / klasör henüz yok).
pub fn local_checked(sc: &Scope) -> Option<HashMap<String, Item>> {
    let mut out = HashMap::new();
    let mut ok = true;
    walk(&sc.root, "", 0, sc, &mut out, &mut ok);
    ok.then_some(out)
}

fn walk(d: &Path, prefix: &str, depth: usize, sc: &Scope, out: &mut HashMap<String, Item>, ok: &mut bool) {
    if depth > MAX_DEPTH {
        return;
    }
    let rd = match fs::read_dir(d) {
        Ok(r) => r,
        Err(e) => {
            if e.kind() != io::ErrorKind::NotFound {
                *ok = false;
            }
            return;
        }
    };
    for e in rd {
        let Ok(e) = e else {
            *ok = false; // dizin okuması ortasında hata: liste eksik olabilir
            continue;
        };
        let Some(raw) = e.file_name().to_str().map(|s| s.to_string()) else { continue };
        let name = nfc(&raw);
        let Ok(ft) = e.file_type() else { continue };
        let rel = format!("{prefix}{name}");
        if ft.is_dir() {
            if sc.skip_hidden_dirs && name.starts_with('.') {
                continue;
            }
            if e.path().join(DEV_MARK).exists() {
                continue;
            }
            out.insert(rel.clone(), Item { rel: rel.clone(), dir: true, size: 0, mtime: 0 });
            walk(&e.path(), &format!("{rel}/"), depth + 1, sc, out, ok);
        } else if is_sync_name(&name, sc.dl) {
            let (size, mtime) = fs::metadata(e.path()).map(|m| (m.len() as i64, mtime_ms(&m))).unwrap_or((0, 0));
            out.insert(rel.clone(), Item { rel, dir: false, size, mtime });
        }
    }
}

/// Manifesto gövdesi: her satır `D|F \t boyut \t mtime(ms) \t yüzde-kodlu yol`.
pub fn manifest_body(sc: &Scope) -> String {
    let mut out = String::new();
    for it in local(sc).values() {
        out.push_str(&format!("{}\t{}\t{}\t{}\n", if it.dir { "D" } else { "F" }, it.size, it.mtime, enc(&it.rel)));
    }
    out
}

/// Varsa siler; silindiyse `true`, zaten yoksa `false`.
pub fn remove_any_if_exists(p: &Path) -> io::Result<bool> {
    if p.symlink_metadata().is_err() {
        return Ok(false);
    }
    remove_any(p).map(|_| true)
}

/// Dosya ya da klasörü kalıcı siler.
pub fn remove_any(p: &Path) -> io::Result<()> {
    if p.is_dir() { fs::remove_dir_all(p) } else { fs::remove_file(p) }
}

// ---------- Karşı cihaz: manifesto ----------

pub struct Manifest {
    pub items: HashMap<String, Item>,
    /// Karşı cihazın protokol sürümü (1 = eski/Android, 2 = toplu aktarım destekli)
    pub proto: u8,
    /// NFC'ye çevrilmeden önceki özgün yollar (yalnızca farklı olanlar): karşıya giden isteklerde bunlar kullanılır
    pub raw: HashMap<String, String>,
}

fn status_err(rel: &str, what: &str) -> ShareError {
    ShareError(format!("{rel}: {what}"))
}

/// Karşıdan kabul edilen en büyük manifesto (bayt); aşarsa eşitleme hata ile durur.
const MAX_MANIFEST: usize = 8 << 20;
/// `pull`: gövde, manifestodaki boyutu en çok bu kadar (bayt) aşabilir (iki istek arasında büyüyen dosya payı).
const PULL_SLACK: u64 = 1 << 20;

/// `hdr`: isteğe eklenen başlıklar (`Scope::hdr`); `X-Sub` varsa karşıdaki o cihaz klasörünün manifestosu gelir.
pub fn fetch_manifest(p: &Peer, dl: bool, hdr: &str) -> Result<Manifest> {
    let mut c = Conn::connect(&p.addr)?;
    c.send(format!("GET /m HTTP/1.1\r\nHost: qs\r\n{hdr}Connection: close\r\n\r\n").as_bytes())?;
    let h = c.read_head()?;
    if h.status() != 200 {
        let code = h.status();
        return err(
            &format!("karşı cihaz Link eşitlemesini desteklemiyor (kod {code}); orada uygulamayı güncelleyin"),
            &format!("the other device does not support Link sync (code {code}); update the app there"),
        );
    }
    if h.header("x-sub") != Some("1") {
        return err(
            "karşı cihaz cihaz-klasörü eşitlemesini desteklemiyor; orada uygulamayı güncelleyin",
            "the other device does not support per-device folder sync; update the app there",
        );
    }
    if dl && h.header("x-root") != Some("dl") {
        return err(
            "karşı cihaz Download eşitlemesini desteklemiyor; orada uygulamayı güncelleyin",
            "the other device does not support Download sync; update the app there",
        );
    }
    // Download eşitlemesi yalnızca eski (dosya başına) protokolle yürür
    let proto = if dl { 1 } else { h.header("x-plan-proto").and_then(|v| v.parse::<u8>().ok()).unwrap_or(1) };
    // Y2: Content-Length ZORUNLU ve sınırlı. Eksik/ayrıştırılamayan (ör. chunked) -> eskiden BOŞ manifesto "başarılı" sayılıp
    // karşı taraftaki her şey silinmiş görünüyordu; > 8 MiB -> eskiden sessizce kesiliyordu. İkisi de artık hata.
    let Some(len) = h.header("content-length").and_then(|v| v.parse::<usize>().ok()) else {
        return err(
            "karşı cihaz manifesto uzunluğunu bildirmedi (Content-Length yok); eşitleme durduruldu",
            "the other device did not send a manifest length (no Content-Length); sync stopped",
        );
    };
    if len > MAX_MANIFEST {
        return err(
            "karşı cihazın manifestosu çok büyük (8 MiB sınırı aşıldı); eşitleme durduruldu",
            "the other device's manifest is too large (over the 8 MiB limit); sync stopped",
        );
    }
    let mut data = Vec::with_capacity(len);
    c.read_body(len, &mut |b| {
        data.extend_from_slice(b);
        Ok(())
    })?;
    let mut items = HashMap::new();
    let mut raws = HashMap::new();
    for ln in String::from_utf8_lossy(&data).split('\n') {
        let a: Vec<&str> = ln.split('\t').collect();
        if a.len() != 4 {
            continue;
        }
        let raw = dec(a[3].trim()).trim_matches('/').to_string();
        if raw.is_empty() {
            continue;
        }
        let rel = nfc(&raw);
        if rel != raw {
            raws.insert(rel.clone(), raw);
        }
        items.insert(
            rel.clone(),
            Item {
                rel,
                dir: a[0].trim() == "D",
                size: a[1].trim().parse().unwrap_or(0),
                mtime: ms(a[2].trim().parse().unwrap_or(0)),
            },
        );
    }
    Ok(Manifest { items, proto, raw: raws })
}

// ---------- Eski protokol (dosya başına istek; Android uyumu) ----------

/// `sc`: dosyanın yazılacağı yerel kapsam (karşı cihazın klasörü); `hdr`: karşıya giden başlıklar (`X-Root`).
fn pull(p: &Peer, it: &Item, sc: &Scope, raw: &HashMap<String, String>, hdr: &str) -> Result<()> {
    let Some(dest) = sc.resolve(&it.rel, false) else { return Ok(()) };
    let parent = dest.parent().unwrap_or(sc.root.as_path()).to_path_buf();
    fs::create_dir_all(&parent)?;
    let mut c = Conn::connect(&p.addr)?;
    let wire = raw.get(&it.rel).unwrap_or(&it.rel);
    c.send(format!("GET /f HTTP/1.1\r\nHost: qs\r\nX-Name: {}\r\n{hdr}Connection: close\r\n\r\n", enc(wire)).as_bytes())?;
    let h = c.read_head()?;
    if h.status() != 200 {
        return Err(status_err(&it.rel, &h.status().to_string()));
    }
    // Y6: Content-Length ZORUNLU ve manifestoda bildirilen boyutla uyumlu olmalı (eskiden eksikse len=0 -> boş dosya yazılıp
    // başarı sayılıyor, fazlaysa peer ne derse o kadar yazıyordu). Dosya iki istek arasında biraz büyüyebilir -> PULL_SLACK payı.
    let Some(len) = h.header("content-length").and_then(|v| v.parse::<usize>().ok()) else {
        return Err(status_err(&it.rel, &l("Content-Length yok", "no Content-Length")));
    };
    if (len as u64) > (it.size.max(0) as u64).saturating_add(PULL_SLACK) {
        return Err(status_err(&it.rel, &l("beklenmeyen dosya boyutu", "unexpected file size")));
    }
    // B1: Link'te (dl değil) tek not dosyası üst sınırı: peer büyük boyut bildirse bile kabul edilmez
    if !sc.dl && (len as u64) > MAX_NOTE_BYTES {
        return Err(status_err(&it.rel, &l("çok büyük (2 MiB sınırı)", "too large (2 MiB limit)")));
    }
    let fname = dest.file_name().and_then(|n| n.to_str()).unwrap_or("f");
    let tmp = parent.join(format!("{fname}.{}.part", rand8()));
    let mut f = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&tmp)
        .map_err(|_| status_err(&it.rel, &l("yazılamadı", "write failed")))?;
    let res = (|| -> Result<()> {
        c.read_body(len, &mut |b| f.write_all(b))?;
        if let Some(mt) = h.header("x-mtime").and_then(|v| v.parse::<i64>().ok()).map(ms).filter(|&m| m > 0) {
            let _ = f.set_modified(time_from_ms(mt));
        }
        Ok(())
    })();
    drop(f);
    if let Err(e) = res {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    let moved = (|| -> io::Result<()> {
        if dest.exists() {
            remove_any(&dest)?
        }
        fs::rename(&tmp, &dest)
    })();
    if let Err(e) = moved {
        let _ = fs::remove_file(&tmp);
        return Err(e.into());
    }
    Ok(())
}

/// `sc`: dosyanın okunduğu yerel kapsam (kendi ağacımız); `hdr`: karşıya giden başlıklar (`X-Root`, `X-Sub`).
fn push(p: &Peer, it: &Item, sc: &Scope, hdr: &str) -> Result<()> {
    let Some(f) = sc.resolve(&it.rel, false) else { return Ok(()) };
    let md = fs::metadata(&f)?;
    let len = md.len();
    let mt = mtime_ms(&md);
    let mut c = Conn::connect(&p.addr)?;
    let head = format!(
        "POST /u HTTP/1.1\r\nHost: qs\r\nX-Name: {}\r\nX-Sync: 1\r\nX-Mtime: {}\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n",
        enc(&it.rel),
        mt,
        hdr,
        len
    );
    c.send(head.as_bytes())?;
    let mut fh = File::open(&f)?;
    let mut buf = vec![0u8; 256 * 1024];
    let mut sent = 0u64;
    while sent < len {
        let want = ((len - sent) as usize).min(buf.len());
        let n = io::Read::read(&mut fh, &mut buf[..want])?;
        if n == 0 {
            break;
        }
        c.send(&buf[..n])?;
        sent += n as u64;
    }
    if sent != len {
        return Err(status_err(&it.rel, &l("dosya değişti", "file changed")));
    }
    if c.read_head()?.status() != 200 {
        return Err(status_err(&it.rel, &l("karşı cihaz kabul etmedi", "refused")));
    }
    Ok(())
}

fn mkdir_remote(p: &Peer, rel: &str, hdr: &str) -> Result<()> {
    let mut c = Conn::connect(&p.addr)?;
    c.send(format!("POST /d HTTP/1.1\r\nHost: qs\r\nX-Name: {}\r\n{hdr}Content-Length: 0\r\nConnection: close\r\n\r\n", enc(rel)).as_bytes())?;
    if c.read_head()?.status() != 200 {
        return Err(status_err(rel, "mkdir"));
    }
    Ok(())
}

// ---------- Protokol 2: toplu aktarım ----------

/// Klasörler ve küçük dosyalar bir pakette toplanır; büyük dosya kendi paketini (kendi bağlantısını) alır.
fn chunks(items: &[Item]) -> Vec<Vec<Item>> {
    let mut out: Vec<Vec<Item>> = Vec::new();
    let mut cur: Vec<Item> = Vec::new();
    let mut bytes = 0i64;
    for it in items {
        if !cur.is_empty() && (bytes + it.size > CHUNK_BYTES || cur.len() >= CHUNK_FILES) {
            out.push(std::mem::take(&mut cur));
            bytes = 0;
        }
        cur.push(it.clone());
        bytes += it.size;
    }
    if !cur.is_empty() {
        out.push(cur);
    }
    out
}

/// Paketi tek akışta gönderir. Dönüş: (pakette dosya sayısı, karşıda yazılamayan kayıt sayısı).
fn push_bundle(p: &Peer, chunk: &[Item], root: &Path, hdr: &str) -> Result<(u32, u32)> {
    let mut c = Conn::connect(&p.addr)?;
    c.send(format!("POST /b HTTP/1.1\r\nHost: qs\r\nX-Plan: 2\r\n{hdr}Connection: close\r\n\r\n").as_bytes())?;
    {
        let mut w = BufWriter::with_capacity(1 << 20, c.stream_mut());
        bundle::send_items(&mut w, root, chunk)?;
        w.flush()?;
    }
    let h = c.read_head()?;
    if h.status() != 200 {
        return Err(status_err("bundle", &h.status().to_string()));
    }
    let files = chunk.iter().filter(|i| !i.dir).count() as u32;
    Ok((files, h.header("x-fail").and_then(|v| v.parse().ok()).unwrap_or(0)))
}

/// Paketteki dosyaları tek akışta alır. Dönüş: (alınan dosya, yazılamayan kayıt).
fn pull_bundle(p: &Peer, chunk: &[Item], root: &Path) -> Result<(u32, u32)> {
    let names = chunk.iter().map(|i| i.rel.as_str()).collect::<Vec<_>>().join("\n");
    let mut c = Conn::connect(&p.addr)?;
    c.send(
        format!("POST /g HTTP/1.1\r\nHost: qs\r\nX-Plan: 2\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", names.len())
            .as_bytes(),
    )?;
    c.send(names.as_bytes())?;
    let h = c.read_head()?;
    if h.status() != 200 {
        return Err(status_err("bundle", &h.status().to_string()));
    }
    let st = bundle::receive(&mut c, root)?;
    Ok((st.files, st.failed))
}

// ---------- Plan ----------

#[derive(Default)]
struct Plan {
    /// Karşıdaki bizim klasörümüzden silinecekler (bizde artık olmayanlar)
    rm_remote: Vec<String>,
    /// Bizdeki karşı cihaz klasöründen silinecekler (karşıda artık olmayanlar)
    rm_local: Vec<String>,
    push: Vec<Item>,
    pull: Vec<Item>,
    mk_remote: Vec<Item>,
    mk_local: Vec<String>,
}

/// Üst klasörler önce: önce `/` sayısı, sonra ad.
fn ordered<'a>(keys: impl IntoIterator<Item = &'a String>) -> Vec<String> {
    let mut v: Vec<String> = keys.into_iter().cloned().collect();
    v.sort_by(|a, b| {
        let (ca, cb) = (a.matches('/').count(), b.matches('/').count());
        ca.cmp(&cb).then_with(|| a.cmp(b))
    });
    v
}

/// `src` ağacındaki, `have` ağacında olmayan ya da farklı olan öğeler: (açılacak klasörler, aktarılacak dosyalar).
/// `src` kaynağın KENDİ verisidir (esas odur); `have` hedefteki cihaz klasörünün o anki hâlidir. Hiçbir şey silinmez.
fn plan_copy(src: &HashMap<String, Item>, have: &HashMap<String, Item>) -> (Vec<Item>, Vec<Item>) {
    let (mut dirs, mut files) = (Vec::new(), Vec::new());
    for k in ordered(src.keys()) {
        let s = &src[&k];
        let h = have.get(&k).filter(|h| h.dir == s.dir);
        if s.dir {
            if h.is_none() {
                dirs.push(s.clone());
            }
        } else if h.map_or(true, |h| h.size != s.size || (s.mtime - h.mtime).abs() > TOL_MS) {
            files.push(s.clone());
        }
    }
    (dirs, files)
}

/// `have` ağacında olup `src` ağacında bulunmayan yollar (kaynakta silinmiş). Yalnızca en üstteki yollar döner:
/// silinen klasörün altındakiler klasörle birlikte gider. `have` her zaman hedefteki cihaz klasörünün kopyasıdır.
fn plan_prune(src: &HashMap<String, Item>, have: &HashMap<String, Item>) -> Vec<String> {
    let gone: Vec<String> = ordered(have.keys().filter(|k| !src.contains_key(*k)));
    let mut top: Vec<String> = Vec::new();
    for k in gone {
        let covered = top.iter().any(|t| k.starts_with(&format!("{t}/")));
        if !covered {
            top.push(k);
        }
    }
    top
}

/// Karşıdaki cihaz klasöründen (`X-Sub`) bir dosya/klasörü sildirir (`POST /r`).
fn remove_remote(p: &Peer, rel: &str, hdr: &str) -> Result<()> {
    let mut c = Conn::connect(&p.addr)?;
    c.send(format!("POST /r HTTP/1.1\r\nHost: qs\r\nX-Name: {}\r\n{hdr}Content-Length: 0\r\nConnection: close\r\n\r\n", enc(rel)).as_bytes())?;
    if c.read_head()?.status() != 200 {
        return Err(status_err(rel, &l("karşı cihaz silmeyi desteklemiyor; orada uygulamayı güncelleyin", "the other device does not support removal; update the app there")));
    }
    Ok(())
}

// ---------- Yürütme ----------

fn note(errs: &mut Vec<String>, peer: &str, e: impl std::fmt::Display) {
    errs.push(format!("{peer}: {e}"));
}

fn note_fail(errs: &mut Vec<String>, peer: &str, fail: u32) {
    if fail > 0 {
        note(errs, peer, l(&format!("{fail} öğe yazılamadı"), &format!("{fail} item(s) failed")));
    }
}

/// Planı uygular; (gönderilen, alınan) döndürür. Hatalar `errs`'e eklenir, işlem sürer.
/// * `own`: bu cihazın kendi kapsamı (gönderilenler buradan okunur).
/// * `theirs`: bu cihazdaki karşı cihaz klasörü (alınanlar buraya yazılır).
/// * `hdr_own` / `hdr_sub`: karşıya giden başlıklar; ilki karşının kendi verisi, ikincisi karşıdaki bizim klasörümüz (`X-Sub`).
fn execute(
    p: &Peer,
    proto: u8,
    own: &Scope,
    theirs: &Scope,
    raw: &HashMap<String, String>,
    hdr_own: &str,
    hdr_sub: &str,
    plan: &Plan,
    errs: &mut Vec<String>,
) -> (u32, u32, u32) {
    let (mut sent, mut got, mut removed) = (0u32, 0u32, 0u32);

    // 0) Aynalama: kaynakta silinenler hedef cihaz klasöründen de silinir
    for rel in &plan.rm_local {
        if let Some(path) = theirs.resolve(rel, true) {
            match remove_any(&path) {
                Ok(()) => removed += 1,
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => note(errs, &p.name, e),
            }
        }
    }
    let mut remote_unsupported = false;
    for r in par_map(&plan.rm_remote, WORKERS, &|rel: &String| remove_remote(p, rel, hdr_sub)) {
        match r {
            Ok(()) => removed += 1,
            Err(e) => {
                if !remote_unsupported {
                    remote_unsupported = true;
                    note(errs, &p.name, e);
                }
            }
        }
    }

    // 1) Yerel klasörler (karşı cihazın klasörü altında)
    if !plan.pull.is_empty() || !plan.mk_local.is_empty() {
        if let Err(e) = ensure_dev_dir(&theirs.root) {
            note(errs, &p.name, e);
            return (sent, got, removed);
        }
    }
    for d in &plan.mk_local {
        if let Some(dir) = theirs.resolve(d, true) {
            if let Err(e) = fs::create_dir_all(dir) {
                note(errs, &p.name, e);
            }
        }
    }

    // 2) Gönder (karşıda bizim adımızı taşıyan klasöre)
    if proto >= bundle::PROTO {
        let mut items = plan.mk_remote.clone(); // klasörler önce
        items.extend(plan.push.iter().cloned());
        let cs = chunks(&items);
        for r in par_map(&cs, WORKERS, &|c: &Vec<Item>| push_bundle(p, c, &own.root, hdr_sub)) {
            match r {
                Ok((files, fail)) => {
                    sent += files.saturating_sub(fail);
                    note_fail(errs, &p.name, fail);
                }
                Err(e) => note(errs, &p.name, e),
            }
        }
    } else {
        for d in &plan.mk_remote {
            if let Err(e) = mkdir_remote(p, &d.rel, hdr_sub) {
                note(errs, &p.name, e);
            }
        }
        for r in par_map(&plan.push, WORKERS, &|it: &Item| push(p, it, own, hdr_sub)) {
            match r {
                Ok(()) => sent += 1,
                Err(e) => note(errs, &p.name, e),
            }
        }
    }

    // 3) Al (karşının kendi verisi, bizdeki onun adlı klasöre)
    if proto >= bundle::PROTO {
        let cs = chunks(&plan.pull);
        for r in par_map(&cs, WORKERS, &|c: &Vec<Item>| pull_bundle(p, c, &theirs.root)) {
            match r {
                Ok((files, fail)) => {
                    got += files;
                    note_fail(errs, &p.name, fail);
                }
                Err(e) => note(errs, &p.name, e),
            }
        }
    } else {
        for r in par_map(&plan.pull, WORKERS, &|it: &Item| pull(p, it, theirs, raw, hdr_own)) {
            match r {
                Ok(()) => got += 1,
                Err(e) => note(errs, &p.name, e),
            }
        }
    }
    (sent, got, removed)
}

/// Seçilen cihazlarla eşitler (ağ + disk; arka plan iş parçacığında çağrılmalı).
/// `me`: bu cihazın ağda yayınlanan adı; karşı cihazlarda bu adla bir klasör açılır.
pub fn run(me: &str, scope: Option<&Scope>, targets: &[Peer]) -> Outcome {
    let mut res = Outcome::default();
    let Some(sc) = scope else {
        res.error = Some(l("Link klasörü yok", "no Link folder"));
        return res;
    };
    if targets.is_empty() {
        res.error = Some(l("cihaz seçilmedi", "no device selected"));
        return res;
    }
    let me_dir = dev_dir(me);
    for p in targets {
        let mut errs = Vec::new();
        let r: Result<()> = (|| {
            let theirs = sc.sub(&dev_dir(&p.name)); // bizdeki karşı cihaz klasörü
            let hdr_own = sc.hdr(None); // karşının kendi verisi
            let hdr_sub = sc.hdr(Some(&me_dir)); // karşıdaki bizim klasörümüz
            // İki yerel tarama ile iki manifesto indirme aynı anda
            let (loc, have_loc, m_sub, m_own) = std::thread::scope(|s| {
                let h1 = s.spawn(|| local_checked(sc));
                let h2 = s.spawn(|| local(&theirs));
                let h3 = s.spawn(|| fetch_manifest(p, sc.dl, &hdr_sub));
                let own = fetch_manifest(p, sc.dl, &hdr_own);
                let sub = h3.join().unwrap_or_else(|_| Err(ShareError("panic".to_string())));
                (h1.join().ok().flatten(), h2.join().unwrap_or_default(), sub, own)
            });
            // Y3: yerel ağaç eksik/okunamadıysa HİÇBİR ŞEY yapma (aksi halde plan_prune karşıdaki kopyaları siler)
            let Some(loc) = loc else {
                return err(
                    "yerel klasör okunamadı; eşitleme durduruldu (karşıdaki kopyalar silinmesin diye)",
                    "could not read the local folder; sync stopped (so copies on the other device are not deleted)",
                );
            };
            let (m_own, m_sub) = (m_own?, m_sub?);
            let (mk_remote, mut push) = plan_copy(&loc, &m_sub.items);
            // Y11: Link'te karşı taraf 2 MiB'tan büyük dosyayı zaten reddeder (B1); eski yolda boşuna gönderilip "connection reset"
            // hatası veriyordu, paket yolunda sessizce atlanıyordu. İki yol aynı olsun: gönderim listesinden çıkar.
            push.retain(|it| sc.dl || (it.size.max(0) as u64) <= MAX_NOTE_BYTES);
            let (mk_local, pull) = plan_copy(&m_own.items, &have_loc);
            let rm_remote = plan_prune(&loc, &m_sub.items);
            // Y1 (KULLANICI KARARI: hayır): karşı cihazın silmeleri bizi etkilemez; bizdeki onun adlı klasör kopyası yedek gibi kalır.
            let rm_local: Vec<String> = Vec::new();
            let plan = Plan { rm_remote, rm_local, push, pull, mk_remote, mk_local: mk_local.into_iter().map(|i| i.rel).collect() };
            let (s, g, rm) = execute(p, m_own.proto, sc, &theirs, &m_own.raw, &hdr_own, &hdr_sub, &plan, &mut errs);
            res.sent += s;
            res.got += g;
            res.removed += rm;
            Ok(())
        })();
        res.errors.append(&mut errs);
        match r {
            Ok(()) => res.peers += 1,
            Err(e) => res.errors.push(format!("{}: {}", p.name, e)),
        }
    }
    res
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("plan_sync_unit_{}_{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    /// Y3: okunamayan kök (burada: klasör yerine dosya) `None`; hiç var olmayan kök boş ağaç; normal klasör dolu ağaç.
    #[test]
    fn local_checked_separates_unreadable_from_missing() {
        let d = tmp("lc");
        fs::write(d.join("n1.txt"), "x").unwrap();
        fs::create_dir_all(d.join("alt")).unwrap();
        fs::write(d.join("alt/n2.txt"), "y").unwrap();
        let ok = local_checked(&Scope::link(&d)).expect("okunabilir klasör");
        assert!(ok.contains_key("n1.txt") && ok.contains_key("alt") && ok.contains_key("alt/n2.txt"));
        assert_eq!(ok.len(), 3);

        let missing = local_checked(&Scope::link(d.join("yok"))).expect("olmayan klasör = boş ağaç");
        assert!(missing.is_empty());

        // klasör yerine düz dosya: read_dir NotFound DEĞİL hata verir -> None (plan_prune'a eksik ağaç gitmesin)
        assert!(local_checked(&Scope::link(d.join("n1.txt"))).is_none());
        // eski `local` davranışı değişmedi: sessizce boş döner
        assert!(local(&Scope::link(d.join("n1.txt"))).is_empty());
        let _ = fs::remove_dir_all(&d);
    }

    /// Y4: kullanıcının kendi dolu klasörü cihaz klasörü yapılmaz; boş/işaretli/yalnız gizli içerikli klasör yapılır.
    #[test]
    fn ensure_dev_dir_refuses_foreign_nonempty_folder() {
        let d = tmp("dev");
        // kullanıcının kendi klasörü (işaretsiz, içinde not var)
        let own = d.join("Telefonum");
        fs::create_dir_all(&own).unwrap();
        fs::write(own.join("not.txt"), "benim").unwrap();
        assert!(ensure_dev_dir(&own).is_err());
        assert!(!own.join(DEV_MARK).exists(), "işaret yazılmamalı");
        assert_eq!(fs::read_to_string(own.join("not.txt")).unwrap(), "benim");

        // yeni klasör: oluşturulur + işaretlenir; ikinci çağrı da başarılı (işaretli klasör içeriği olsa bile)
        let fresh = d.join("Yeni");
        ensure_dev_dir(&fresh).unwrap();
        assert!(fresh.join(DEV_MARK).exists());
        fs::write(fresh.join("a.txt"), "x").unwrap();
        ensure_dev_dir(&fresh).unwrap();

        // boş klasör ve yalnızca gizli öğe içeren klasör işaretlenebilir
        let empty = d.join("Bos");
        fs::create_dir_all(&empty).unwrap();
        ensure_dev_dir(&empty).unwrap();
        let hid = d.join("Gizli");
        fs::create_dir_all(&hid).unwrap();
        fs::write(hid.join(".DS_Store"), "").unwrap();
        ensure_dev_dir(&hid).unwrap();
        assert!(hid.join(DEV_MARK).exists());
        let _ = fs::remove_dir_all(&d);
    }
}
