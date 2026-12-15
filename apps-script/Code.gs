// ============================================================================
// PERPUSTAKAAN CERITA ANAK - GOOGLE APPS SCRIPT (WEB + ANDROID JSON API)
// ============================================================================
const APP_TITLE = 'Perpustakaan Cerita Anak';
const FOLDER_ID = '1MYYESqaq9f9oeYhy6iuYZYjNR_PbjgUx';

const MAX_FLIPBOOK_BYTES = 100 * 1024 * 1024; // Batas 100 MB untuk mode buku interaktif
const CHUNK_BYTES = 3 * 1024 * 1024;          // Ukuran potongan unduhan (3 MB) agar aman dari batas Apps Script
const MAX_FOLDER_DEPTH = 6;
const CATALOG_CACHE_KEY = 'KATALOG_CERITA_ANAK_V1';
const CATALOG_CACHE_TTL = 300; // 5 menit

function jsonOut_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function doGet(e) {
  const params = (e && e.parameter) ? e.parameter : {};
  const action = params.action || '';

  // ===== MODE REST API UNTUK APLIKASI ANDROID =====
  if (action) {
    try {
      if (action === 'ping') {
        return jsonOut_({ ok: true, app: APP_TITLE, version: 2 });
      }
      if (action === 'catalog') {
        const force = params.force === '1' || params.force === 'true';
        return jsonOut_({ ok: true, data: getDaftarBuku(force) });
      }
      if (action === 'view') {
        const id = params.id || '';
        const views = id ? recordBookView(id) : 0;
        return jsonOut_({ ok: true, views: views });
      }
      if (action === 'pdfInfo') {
        const id = params.id || '';
        if (!id) throw new Error('Parameter id wajib diisi.');
        return jsonOut_({ ok: true, data: getPdfInfo(id) });
      }
      if (action === 'pdfChunk') {
        const id = params.id || '';
        const index = parseInt(params.index || '0', 10);
        if (!id) throw new Error('Parameter id wajib diisi.');
        return jsonOut_({ ok: true, chunk: getPdfChunk(id, index) });
      }
      return jsonOut_({ ok: false, error: 'Action tidak dikenal: ' + action });
    } catch (err) {
      return jsonOut_({ ok: false, error: err && err.message ? err.message : String(err) });
    }
  }

  // ===== MODE WEB BIASA (TETAP KOMPATIBEL DENGAN VERSI WEB) =====
  return HtmlService.createHtmlOutputFromFile('Index')
    .setTitle(APP_TITLE)
    .addMetaTag('viewport', 'width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no')
    .setXFrameOptionsMode(HtmlService.XFrameOptionsMode.ALLOWALL);
}

// ============================================================================
// CACHE BESAR (dipecah per 90.000 karakter karena batas CacheService 100 KB)
// ============================================================================
function putLargeCache_(key, str, ttl) {
  const cache = CacheService.getScriptCache();
  const size = 90000;
  const parts = Math.ceil(str.length / size);
  const obj = {};
  obj[key + '_n'] = String(parts);
  for (let i = 0; i < parts; i++) obj[key + '_' + i] = str.substr(i * size, size);
  cache.putAll(obj, ttl);
}

function getLargeCache_(key) {
  const cache = CacheService.getScriptCache();
  const n = parseInt(cache.get(key + '_n') || '0', 10);
  if (!n) return null;
  const keys = [];
  for (let i = 0; i < n; i++) keys.push(key + '_' + i);
  const got = cache.getAll(keys);
  let out = '';
  for (let i = 0; i < n; i++) {
    if (got[key + '_' + i] === undefined) return null;
    out += got[key + '_' + i];
  }
  return out;
}

// ============================================================================
// KATALOG BUKU (KATEGORI = NAMA FOLDER DI GOOGLE DRIVE)
// ============================================================================
function buildCatalogData_() {
  const rootFolder = DriveApp.getFolderById(FOLDER_ID);
  const daftarBuku = [];
  const kategoriSet = new Set();
  const seenFileIds = new Set();

  collectPdfsFromFolder_(rootFolder, 'Umum', daftarBuku, kategoriSet, seenFileIds);

  const subFolders = rootFolder.getFolders();
  while (subFolders.hasNext()) {
    const sub = subFolders.next();
    scanFolderRecursive_(sub, sub.getName().trim(), daftarBuku, kategoriSet, seenFileIds, 1);
  }

  daftarBuku.sort((a, b) => a.nama.localeCompare(b.nama, 'id'));

  const kategoriList = Array.from(kategoriSet).sort((a, b) => {
    if (a === 'Umum' && b !== 'Umum') return 1;
    if (b === 'Umum' && a !== 'Umum') return -1;
    return a.localeCompare(b, 'id');
  });

  return { books: daftarBuku, categories: kategoriList, updatedAt: new Date().toISOString() };
}

function scanFolderRecursive_(folder, categoryPath, daftarBuku, kategoriSet, seenFileIds, depth) {
  collectPdfsFromFolder_(folder, categoryPath, daftarBuku, kategoriSet, seenFileIds);
  if (depth >= MAX_FOLDER_DEPTH) return;

  const childFolders = folder.getFolders();
  while (childFolders.hasNext()) {
    const child = childFolders.next();
    scanFolderRecursive_(child, categoryPath + ' / ' + child.getName().trim(), daftarBuku, kategoriSet, seenFileIds, depth + 1);
  }
}

function collectPdfsFromFolder_(folder, kategori, daftarBuku, kategoriSet, seenFileIds) {
  const files = folder.getFilesByType(MimeType.PDF);
  let hasFile = false;

  while (files.hasNext()) {
    const file = files.next();
    const id = file.getId();
    if (seenFileIds.has(id)) continue;
    seenFileIds.add(id);

    hasFile = true;
    const sizeBytes = file.getSize();

    daftarBuku.push({
      id: id,
      nama: file.getName().replace(/\.pdf$/i, ''),
      kategori: kategori,
      sizeBytes: sizeBytes,
      ukuran: (sizeBytes / (1024 * 1024)).toFixed(2) + ' MB',
      tanggalMs: file.getLastUpdated().getTime(),
      tanggalText: Utilities.formatDate(file.getLastUpdated(), 'Asia/Jakarta', 'dd MMM yyyy'),
      thumbnailUrl: 'https://drive.google.com/thumbnail?id=' + id + '&sz=w400',
      previewUrl: 'https://drive.google.com/file/d/' + id + '/preview',
      downloadUrl: 'https://drive.google.com/uc?export=download&id=' + id
    });
  }

  if (hasFile) kategoriSet.add(kategori);
}

function getDaftarBuku(forceRefresh) {
  try {
    if (!forceRefresh) {
      const cached = getLargeCache_(CATALOG_CACHE_KEY);
      if (cached) return attachViewCounts_(JSON.parse(cached));
    }
    const payload = buildCatalogData_();
    try { putLargeCache_(CATALOG_CACHE_KEY, JSON.stringify(payload), CATALOG_CACHE_TTL); } catch (e) {}
    return attachViewCounts_(payload);
  } catch (error) {
    throw new Error('Gagal membaca folder Google Drive: ' + error.message);
  }
}

function attachViewCounts_(payload) {
  const views = getViewCountsMap_();
  payload.books = payload.books.map(book => {
    book.views = views[book.id] || 0;
    return book;
  });
  return payload;
}

function getViewCountsMap_() {
  try {
    const raw = PropertiesService.getScriptProperties().getProperty('BOOK_VIEWS_MAP');
    return raw ? JSON.parse(raw) : {};
  } catch (e) {
    return {};
  }
}

function recordBookView(fileId) {
  try {
    const lock = LockService.getScriptLock();
    if (!lock.tryLock(3000)) return 0;
    try {
      const props = PropertiesService.getScriptProperties();
      const raw = props.getProperty('BOOK_VIEWS_MAP');
      const map = raw ? JSON.parse(raw) : {};
      map[fileId] = (map[fileId] || 0) + 1;
      const str = JSON.stringify(map);
      if (str.length < 8500) props.setProperty('BOOK_VIEWS_MAP', str);
      return map[fileId];
    } finally {
      lock.releaseLock();
    }
  } catch (e) {
    return 0;
  }
}

// ============================================================================
// PENGAMBILAN PDF (DIPOTONG-POTONG AGAR FILE HINGGA 100 MB BISA DIBACA)
// ============================================================================
function isFileInLibrary_(file) {
  const cache = CacheService.getScriptCache();
  const key = 'OKFILE_' + file.getId();
  if (cache.get(key) === '1') return true;

  let level = [file];
  for (let depth = 0; depth <= MAX_FOLDER_DEPTH + 1; depth++) {
    const next = [];
    for (let i = 0; i < level.length; i++) {
      const parents = level[i].getParents();
      while (parents.hasNext()) {
        const p = parents.next();
        if (p.getId() === FOLDER_ID) {
          cache.put(key, '1', 21600);
          return true;
        }
        next.push(p);
      }
    }
    if (next.length === 0) break;
    level = next;
  }
  return false;
}

function getPdfInfo(fileId) {
  try {
    const file = DriveApp.getFileById(fileId);
    if (!isFileInLibrary_(file)) throw new Error('File tidak termasuk koleksi perpustakaan.');

    const sizeBytes = file.getSize();
    const sizeMB = (sizeBytes / (1024 * 1024)).toFixed(2);

    if (sizeBytes > MAX_FLIPBOOK_BYTES) {
      return { tooLarge: true, sizeMB: sizeMB };
    }
    return {
      tooLarge: false,
      sizeBytes: sizeBytes,
      sizeMB: sizeMB,
      chunkBytes: CHUNK_BYTES,
      totalChunks: Math.max(1, Math.ceil(sizeBytes / CHUNK_BYTES))
    };
  } catch (error) {
    throw new Error('Gagal memuat info PDF: ' + error.message);
  }
}

function getPdfChunk(fileId, index) {
  try {
    const file = DriveApp.getFileById(fileId);
    if (!isFileInLibrary_(file)) throw new Error('File tidak termasuk koleksi perpustakaan.');

    const sizeBytes = file.getSize();
    const start = index * CHUNK_BYTES;
    if (start >= sizeBytes) return '';
    const end = Math.min(sizeBytes, start + CHUNK_BYTES) - 1;

    try {
      const resp = UrlFetchApp.fetch(
        'https://www.googleapis.com/drive/v3/files/' + fileId + '?alt=media',
        {
          headers: {
            Authorization: 'Bearer ' + ScriptApp.getOAuthToken(),
            Range: 'bytes=' + start + '-' + end
          },
          muteHttpExceptions: true
        }
      );
      const code = resp.getResponseCode();
      if (code === 206) {
        return Utilities.base64Encode(resp.getContent());
      }
      if (code === 200) {
        const all = resp.getContent();
        return Utilities.base64Encode(all.slice(start, end + 1));
      }
    } catch (e) {
      // lanjut ke cara cadangan
    }

    const bytes = file.getBlob().getBytes();
    return Utilities.base64Encode(bytes.slice(start, end + 1));
  } catch (error) {
    throw new Error('Gagal memuat potongan PDF: ' + error.message);
  }
}
