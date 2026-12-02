"""Builds a demo library of public-domain books for Start-LocalServer.ps1 -Demo: thirteen ebooks from Standard
Ebooks (their editions and covers are dedicated to the public domain) and two LibriVox recordings (public domain)
that go with two of them, so the server has real pairs to sync. The pictures in the README come from this library.

    python server/local/make_demo.py <root> <downloads> [<comics>]

<downloads> keeps the fetched files between runs (about 250 MB); <root> gets a Calibre-shaped library, an
audiobook folder and a database seeded with two test accounts whose generated passwords are written to
credentials.txt. With <comics> it also lays out six public-domain comic issues from the Internet Archive there, as a
comics folder (publisher, series, issue). All the folders belong under build/, which Git ignores. Syncing needs ffmpeg and ffprobe on PATH."""
import hashlib, html, json, os, re, secrets, shutil, sqlite3, sys, time, urllib.parse, urllib.request, zipfile

root, downloads = sys.argv[1], sys.argv[2]
comics = sys.argv[3] if len(sys.argv) > 3 else None
ebooks, audio, data = (os.path.join(root, d) for d in ('ebooks', 'audiobooks', 'data'))
for d in (ebooks, audio, data, os.path.join(downloads, 'epub'), os.path.join(downloads, 'audio')):
    os.makedirs(d, exist_ok=True)

BOOKS = [  # Standard Ebooks path, title, author, series, index, first published, genres
    ('arthur-conan-doyle/a-study-in-scarlet', 'A Study in Scarlet', 'Arthur Conan Doyle', 'Sherlock Holmes', 1, 1887, ['Mystery']),
    ('arthur-conan-doyle/the-sign-of-the-four', 'The Sign of the Four', 'Arthur Conan Doyle', 'Sherlock Holmes', 2, 1890, ['Mystery']),
    ('arthur-conan-doyle/the-adventures-of-sherlock-holmes', 'The Adventures of Sherlock Holmes', 'Arthur Conan Doyle', 'Sherlock Holmes', 3, 1892, ['Mystery', 'Short stories']),
    ('arthur-conan-doyle/the-memoirs-of-sherlock-holmes', 'The Memoirs of Sherlock Holmes', 'Arthur Conan Doyle', 'Sherlock Holmes', 4, 1894, ['Mystery', 'Short stories']),
    ('arthur-conan-doyle/the-hound-of-the-baskervilles', 'The Hound of the Baskervilles', 'Arthur Conan Doyle', 'Sherlock Holmes', 5, 1902, ['Mystery']),
    ('arthur-conan-doyle/the-return-of-sherlock-holmes', 'The Return of Sherlock Holmes', 'Arthur Conan Doyle', 'Sherlock Holmes', 6, 1905, ['Mystery', 'Short stories']),
    ('h-g-wells/the-time-machine', 'The Time Machine', 'H. G. Wells', None, None, 1895, ['Science fiction']),
    ('h-g-wells/the-war-of-the-worlds', 'The War of the Worlds', 'H. G. Wells', None, None, 1898, ['Science fiction']),
    ('jane-austen/pride-and-prejudice', 'Pride and Prejudice', 'Jane Austen', None, None, 1813, ['Fiction']),
    ('bram-stoker/dracula', 'Dracula', 'Bram Stoker', None, None, 1897, ['Horror']),
    ('mary-shelley/frankenstein', 'Frankenstein', 'Mary Shelley', None, None, 1818, ['Horror', 'Science fiction']),
    ('lewis-carroll/alices-adventures-in-wonderland/john-tenniel', "Alice's Adventures in Wonderland", 'Lewis Carroll', None, None, 1865, ['Fantasy', 'Children']),
    ('robert-louis-stevenson/treasure-island/milo-winter', 'Treasure Island', 'Robert Louis Stevenson', None, None, 1883, ['Adventure']),
]
RECORDINGS = [  # Internet Archive item (LibriVox), title, author, the volunteer who read it
    ('studyinscarlet_0811_librivox', 'A Study in Scarlet', 'Arthur Conan Doyle', 'Laurie Anne Walden'),
    ('timemachine_sjm_librivox', 'The Time Machine', 'H. G. Wells', 'Mark Nelson'),
]
COMICS = [  # Internet Archive item, file, SHA-256, size, folder and file name in the comics library
    ('cowgirl-romances-008', 'Cowgirl Romances 008.cbz', '6108fc5a4708658619dbe63387bfec8956e818d50e657a77e2e14facc01c153c', 20765698, 'Fiction House/Cowgirl Romances (1951-1952)/Cowgirl Romances 008.cbz'),
    ('cowgirl-romances-009', 'Cowgirl Romances 009.cbz', '4f59704c365e714dacfa9ce37603c216bcbcd51fb4980cd125b90d8bd619607a', 26155866, 'Fiction House/Cowgirl Romances (1951-1952)/Cowgirl Romances 009.cbz'),
    ('cowgirl-romances-010', 'Cowgirl Romances 010.cbz', 'b2a1c235a88400610e2c84253edcd66b8f9c0cfe061e604df48e0a5ccaef215a', 75414247, 'Fiction House/Cowgirl Romances (1951-1952)/Cowgirl Romances 010.cbz'),
    ('cowgirl-romances-011', 'Cowgirl Romances 011.cbz', '8e93dcd8209b29c06510b08ee20665c60c68202da7a03d938b6157ce5037ae90', 22940429, 'Fiction House/Cowgirl Romances (1951-1952)/Cowgirl Romances 011.cbz'),
    ('hillman-pirates-comics-001', 'Hillman___Pirates_Comics_001.cbz', 'b250deff8c68883c59fa35d07b183d34f04f4e5cdca1c8d198d2d286e0bdb522', 20595974, 'Hillman Periodicals/Pirates Comics (1950)/Pirates Comics 001.cbz'),
    ('koko-and-kola-001', 'Koko and Kola 001 (Magazine Enterprises) (1946) (c2c) (Mark Bowen) (unrefined version).cbz', '2a386507eb7bbc9eb20657d306ec13f4485b0e7f406ec7c5135fccc4160b0ee9', 66739753, 'Magazine Enterprises/Koko and Kola (1946)/Koko and Kola 001.cbz'),
]


def fetch(url, to):
    if os.path.exists(to) and os.path.getsize(to) > 0:
        return
    print('fetching', url)
    request = urllib.request.Request(url, headers={'User-Agent': 'unison-demo-library'})
    with urllib.request.urlopen(request, timeout=600) as r, open(to + '.part', 'wb') as f:
        shutil.copyfileobj(r, f)
    os.replace(to + '.part', to)


meta = os.path.join(ebooks, 'metadata.db')
if not os.path.exists(meta):
    db = sqlite3.connect(meta)
    db.executescript('''
      CREATE TABLE books (id INTEGER PRIMARY KEY, title TEXT, path TEXT, has_cover INTEGER DEFAULT 0, series_index REAL DEFAULT 1, pubdate TEXT);
      CREATE TABLE authors (id INTEGER PRIMARY KEY, name TEXT UNIQUE); CREATE TABLE books_authors_link (book INTEGER, author INTEGER);
      CREATE TABLE series (id INTEGER PRIMARY KEY, name TEXT UNIQUE); CREATE TABLE books_series_link (book INTEGER, series INTEGER);
      CREATE TABLE tags (id INTEGER PRIMARY KEY, name TEXT UNIQUE); CREATE TABLE books_tags_link (book INTEGER, tag INTEGER);
      CREATE TABLE ratings (id INTEGER PRIMARY KEY, rating INTEGER); CREATE TABLE books_ratings_link (book INTEGER, rating INTEGER);
      CREATE TABLE comments (book INTEGER, text TEXT);
      CREATE TABLE publishers (id INTEGER PRIMARY KEY, name TEXT UNIQUE); CREATE TABLE books_publishers_link (book INTEGER, publisher INTEGER);
      CREATE TABLE languages (id INTEGER PRIMARY KEY, lang_code TEXT UNIQUE); CREATE TABLE books_languages_link (book INTEGER, lang_code INTEGER);
      CREATE TABLE data (book INTEGER, format TEXT, name TEXT);
      INSERT INTO languages (id, lang_code) VALUES (1, 'eng');
    ''')
    def one(table, name):
        db.execute(f'INSERT OR IGNORE INTO {table} (name) VALUES (?)', (name,))
        return db.execute(f'SELECT id FROM {table} WHERE name = ?', (name,)).fetchone()[0]
    for i, (path, title, author, series, index, year, genres) in enumerate(BOOKS, 1):
        name = path.replace('/', '_')
        source = os.path.join(downloads, 'epub', name + '.epub')
        fetch(f'https://standardebooks.org/ebooks/{path}/downloads/{name}.epub?source=download', source)
        folder, file = f'{author}/{title} ({i})', f'{title} - {author}'
        os.makedirs(os.path.join(ebooks, folder), exist_ok=True)
        shutil.copyfile(source, os.path.join(ebooks, folder, file + '.epub'))
        about, cover = None, 0
        with zipfile.ZipFile(source) as z:
            opf = re.search(r'full-path="([^"]+)"', z.read('META-INF/container.xml').decode()).group(1)
            package = z.read(opf).decode('utf-8')
            m = re.search(r'<dc:description[^>]*>(.*?)</dc:description>', package, re.S)
            if m: about = re.sub(r'<[^>]+>', '', html.unescape(m.group(1))).strip()
            m = re.search(r'<item[^>]*href="([^"]+\.jpe?g)"[^>]*properties="[^"]*cover-image', package)
            if m:
                with open(os.path.join(ebooks, folder, 'cover.jpg'), 'wb') as f:
                    f.write(z.read(os.path.dirname(opf) + '/' + m.group(1)))
                cover = 1
        db.execute('INSERT INTO books (id, title, path, has_cover, series_index, pubdate) VALUES (?, ?, ?, ?, ?, ?)', (i, title, folder, cover, index or 1, f'{year:04d}-01-01'))
        db.execute('INSERT INTO books_authors_link VALUES (?, ?)', (i, one('authors', author)))
        if series: db.execute('INSERT INTO books_series_link VALUES (?, ?)', (i, one('series', series)))
        for g in genres: db.execute('INSERT INTO books_tags_link VALUES (?, ?)', (i, one('tags', g)))
        if about: db.execute('INSERT INTO comments VALUES (?, ?)', (i, about))
        db.execute('INSERT INTO books_publishers_link VALUES (?, ?)', (i, one('publishers', 'Standard Ebooks')))
        db.execute('INSERT INTO books_languages_link VALUES (?, 1)', (i,))
        db.execute("INSERT INTO data VALUES (?, 'EPUB', ?)", (i, file))
    db.commit(); db.close()

for item, title, author, reader in RECORDINGS:
    folder = os.path.join(audio, author, title)
    if os.path.exists(os.path.join(folder, 'metadata.json')):
        continue
    kept = os.path.join(downloads, 'audio', item)
    os.makedirs(kept, exist_ok=True)
    os.makedirs(folder, exist_ok=True)
    with urllib.request.urlopen(urllib.request.Request(f'https://archive.org/metadata/{item}', headers={'User-Agent': 'unison-demo-library'}), timeout=60) as r:
        files = sorted(f['name'] for f in json.load(r)['files'] if f['name'].endswith('_64kb.mp3'))
    for part, name in enumerate(files, 1):
        fetch(f'https://archive.org/download/{item}/{name}', os.path.join(kept, name))
        # The file's name is what the player shows for the track, so give it a readable one.
        shutil.copyfile(os.path.join(kept, name), os.path.join(folder, f'Part {part}.mp3'))
    # The sidecar Audiobookshelf would write: it names the reader, which the files' own tags do not.
    with open(os.path.join(folder, 'metadata.json'), 'w', encoding='utf-8') as f:
        json.dump({'title': title, 'authors': [author], 'narrators': [reader], 'publisher': 'LibriVox', 'language': 'English'}, f, indent=2)

if comics:
    # The files are only data: they are checked against the pinned hash and copied, never opened or run here.
    for item, name, digest, size, target in COMICS:
        kept = os.path.join(downloads, 'comics', item + '.cbz')
        os.makedirs(os.path.dirname(kept), exist_ok=True)
        fetch(f'https://archive.org/download/{item}/{urllib.parse.quote(name)}', kept)
        with open(kept, 'rb') as f:
            if hashlib.sha256(f.read()).hexdigest() != digest:
                os.remove(kept)
                sys.exit(f'{item}: the download does not match its pinned SHA-256; it was removed.')
        target = os.path.join(comics, *target.split('/'))
        if not os.path.exists(target):
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(kept, 'rb') as f:
                is_7z = f.read(6) == b'7z\xbc\xaf\x27\x1c'
            if is_7z:
                # Some Internet Archive ".cbz" files are 7-Zip archives, which the server does not read: repack the pages
                # as a ZIP (bsdtar, the `tar` that Windows ships, reads 7-Zip; the pages are images, so they are stored).
                import subprocess, tempfile
                with tempfile.TemporaryDirectory() as tmp:
                    subprocess.run(['tar', '-xf', kept, '-C', tmp], check=True)
                    with zipfile.ZipFile(target + '.part', 'w', zipfile.ZIP_STORED) as z:
                        for dirpath, _, names in sorted(os.walk(tmp)):
                            for n in sorted(names):
                                full = os.path.join(dirpath, n)
                                z.write(full, os.path.relpath(full, tmp).replace(os.sep, '/'))
                os.replace(target + '.part', target)
            else:
                shutil.copyfile(kept, target)

catalog = os.path.join(data, 'catalog.db')
if not os.path.exists(catalog):
    db = sqlite3.connect(catalog)
    # The same statement the server runs; it finds the table already there and seeds nothing over it.
    db.execute("CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE COLLATE NOCASE, hash TEXT NOT NULL DEFAULT '', salt TEXT NOT NULL DEFAULT '', role TEXT NOT NULL DEFAULT 'member', created INTEGER NOT NULL)")
    lines = []
    for uid, name, role in ((1, 'admin', 'admin'), (2, 'reader', 'member')):
        password, salt = secrets.token_urlsafe(12), secrets.token_hex(16)
        digest = hashlib.pbkdf2_hmac('sha256', password.encode(), salt.encode(), 120_000, 32).hex()
        db.execute('INSERT INTO users (id, name, hash, salt, role, created) VALUES (?, ?, ?, ?, ?, ?)', (uid, name, digest, salt, role, int(time.time() * 1000)))
        lines.append(f'{name} {password}')
    db.commit(); db.close()
    with open(os.path.join(root, 'credentials.txt'), 'w') as f:
        f.write('\n'.join(lines) + '\n')
print('demo library ready in', root)
