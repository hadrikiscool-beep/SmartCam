"""Downloads the Unsplash Lite photos at training size and derives principle labels.

Labels come from people: a photo that users filed under collections called "Symmetry" or
"Minimalism" is a (noisy) example of that principle. See https://unsplash.com/data for the terms;
the photos may be used for training but not redistributed, so they stay out of the repository.
"""
import argparse, collections, concurrent.futures as cf, csv, json, os, random, re, time, urllib.request, zipfile

INDEX = "https://unsplash-datasets.s3.amazonaws.com/lite/latest/unsplash-research-dataset-lite-latest.zip"
HOST = "https://images.unsplash.com/"
# Same order as the `head` numbers in engine/Principle.kt.
HEADS = {
    "symmetry": r"symmetr|reflection|mirror",
    "negative_space": r"negative space|minimal|copy ?space|empty space|white ?space",
    "leading_lines": r"leading lines?|\blines\b|\broads?\b|pathway|vanishing|perspective",
    "emphasis": r"\bmacro\b|close.?up|\bfocus\b|bokeh|isolated",
    "pattern": r"pattern|texture|repetition",
}
csv.field_size_limit(10 ** 8)


def rows(path):
    with open(path, newline="") as f:
        yield from csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE)


def labels(folder):
    rx = [re.compile(p, re.I) for p in HEADS.values()]
    filed = collections.defaultdict(lambda: [0] * len(rx))
    tagged = collections.defaultdict(lambda: [0] * len(rx))
    for r in rows(f"{folder}/collections.tsv000"):
        for i, c in enumerate(rx):
            if c.search(r["collection_title"] or ""):
                filed[r["photo_id"]][i] += 1
    for r in rows(f"{folder}/keywords.tsv000"):
        for i, c in enumerate(rx):
            if c.search(r["keyword"] or ""):
                tagged[r["photo_id"]][i] = 1
    # 1: two people agree, or a person and a tag. 0: no sign of it. -1: a single hint, left out of the loss.
    out = {}
    for r in rows(f"{folder}/photos.tsv000"):
        k = r["photo_id"]
        out[k] = [1 if a >= 2 or (a and b) else -1 if a or b else 0 for a, b in zip(filed[k], tagged[k])]
    return out


def fetch(job):
    url, path = job
    if os.path.exists(path):
        return True
    for i in range(4):
        try:
            with urllib.request.urlopen(url + "?w=320&h=320&fit=max&fm=jpg&q=85", timeout=30) as r:
                data = r.read()
            with open(path + ".part", "wb") as f:
                f.write(data)
            os.replace(path + ".part", path)
            return True
        except OSError:
            time.sleep(1 + 2 * i)
    return False


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("--index", default="data/unsplash", help="folder with the unpacked .tsv000 files")
    a.add_argument("--photos", type=int, default=16000)
    a.add_argument("--threads", type=int, default=24)
    a = a.parse_args()
    os.makedirs("data/photos", exist_ok=True)
    if not os.path.exists(f"{a.index}/photos.tsv000"):
        os.makedirs(a.index, exist_ok=True)
        urllib.request.urlretrieve(INDEX, f"{a.index}/lite.zip")
        zipfile.ZipFile(f"{a.index}/lite.zip").extractall(a.index)
    lab = labels(a.index)
    urls = {r["photo_id"]: r["photo_image_url"] for r in rows(f"{a.index}/photos.tsv000")
            if r["photo_image_url"].startswith(HOST)}  # a few rows are malformed
    # Every labelled photo first, then a random sample of the rest.
    ids = sorted(urls)
    random.Random(0).shuffle(ids)
    ids.sort(key=lambda k: 1 not in lab[k])
    ids = ids[:a.photos]
    t = time.time()
    with cf.ThreadPoolExecutor(a.threads) as pool:
        ok = list(pool.map(fetch, [(urls[k], f"data/photos/{k}.jpg") for k in ids]))
    kept = {k: lab[k] for k, o in zip(ids, ok) if o}
    json.dump(kept, open("data/labels.json", "w"))
    print(f"{len(kept)}/{len(ids)} photos in {time.time() - t:.0f}s;",
          {h: sum(v[i] == 1 for v in kept.values()) for i, h in enumerate(HEADS)})
