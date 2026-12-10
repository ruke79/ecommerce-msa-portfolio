#!/usr/bin/env python3
"""負荷テスト用のカタログデータ生成器 — 数千万個まで。

二つの分類(--taxonomy):

  dept (既定)  大型ショッピングモールの百貨店式分類を模した内蔵分類 — 大分類 20 個 · 小分類約 120 個。
               名前 · 説明 · オプション(衣類のサイズ、靴のサイズ、保存容量、重量、まとめ数、本の形態 …) ·
               価格帯が小分類ごとに異なる。シードと名前が同じ大分類(fashion · books · food ·
               furniture · consumer electronics)はその id をそのまま使い、小分類を足す。
  seed         リポジトリのシード CSV(商品 250 個)をテンプレートに増殖 — 以前の動作。

なぜ分類が重要か: カテゴリ一覧 · フィルター · ソートのコストは **一つのカテゴリに何個が集まるか** に
左右される。シード分類(小分類 15 個)に 2,000 万個を入れると小分類一つに 130 万個が入り、現実と
違う問題を測ることになる。小分類 120 個なら小分類あたり約 17 万個だ。

参照整合性を守る:
    category → subcategory → product → product_sku → product_size(sku_code を含む)
                                    └→ product_subcategory
    product_sku.color_id → product_color(シードの色を共有する)

使い方:
    # 容量 · 行数だけを先に見る(何も書かない)
    ./ops/tools/generate-catalog-data.py --products 20000000 --estimate

    # PostgreSQL に直接投入 — 大量ならこちらだけが現実的だ
    ./ops/tools/generate-catalog-data.py --products 20000000 \\
        --copy "postgresql://product:pw@localhost:5435/productdb?sslmode=require" --yes

    # 途中で途切れたら同じコマンドに --resume — すでに入ったバッチの次から続ける
    # 負荷テストが終わったら消す(--id-offset 範囲の商品 · SKU · サイズ · 連結だけ)
    ./ops/tools/generate-catalog-data.py --products 20000000 --copy "…" --purge --yes

    # バッチジョブで投入経路まで検証するなら CSV(少量だけ — バッチジョブは画像を SKU ごとにアップロードする)
    ./ops/tools/generate-catalog-data.py --products 5000 --out /tmp/bigcsv

メモリ: バッチ(--chunk、既定 2 万商品)単位で作ってすぐ COPY · コミットする。商品数と関係なく
メモリはバッチ一つ分だけを使う(以前はすべてメモリに載せて数百万個で止まった)。

⚠️ 本番 DB に入れる前に --estimate でディスクを確認すること。100 万個以上は --yes なしでは始めない。
"""
from __future__ import annotations

import argparse
import csv
import io
import random
import re
import sys
import time
from datetime import date, timedelta
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SEED = REPO / "catalog-service/src/main/resources/csv"
IMAGES = REPO / "catalog-service/src/main/resources/images"

# ── 内蔵分類 ────────────────────────────────────────────────────────────────
#
# (大分類, 画像プール, 比重, 形容詞, [(小分類, オプション種類, (最低価格, 最高価格), 名詞 …)])
#
# 画像プールはリポジトリにある商品画像フォルダーの名前だ(images/<プール>/)。新しい大分類に合う写真は
# ないので最も近いプールを借りて使う — 負荷テスト用データなので「描画されるか」だけ合えばよい。
# 比重は大型ショッピングモールの商品数の分布を大まかに真似る(本 · 衣類 · 生活用品が多く、楽器 · 自動車が少ない)。
TAXONOMY = [
    ("fashion", "fashion", 13,
     ["Classic", "Slim-Fit", "Relaxed", "Lightweight", "Organic Cotton", "Everyday", "Vintage", "Stretch"],
     [("men's clothing", "apparel", (12, 120), ["T-Shirt", "Oxford Shirt", "Chino Pants", "Hoodie", "Denim Jacket", "Polo Shirt", "Cargo Shorts"]),
      ("women's clothing", "apparel", (12, 150), ["Blouse", "Midi Dress", "Cardigan", "Wide-Leg Pants", "Knit Sweater", "Pleated Skirt", "Trench Coat"]),
      ("accessories", "single", (8, 90), ["Leather Belt", "Wool Scarf", "Baseball Cap", "Bucket Hat", "Sunglasses", "Card Wallet"]),
      ("shoes", "shoes", (25, 180), ["Running Shoes", "Leather Loafers", "Canvas Sneakers", "Chelsea Boots", "Sandals", "Hiking Boots"]),
      ("jewelry", "single", (15, 400), ["Pendant Necklace", "Hoop Earrings", "Charm Bracelet", "Signet Ring", "Stud Earrings"]),
      ("handbags", "single", (30, 350), ["Tote Bag", "Crossbody Bag", "Backpack", "Clutch", "Shoulder Bag"]),
      ("kids' clothing", "apparel", (8, 60), ["Graphic Tee", "Jogger Pants", "Rain Jacket", "Pajama Set", "Fleece Hoodie"]),
      ("luggage", "dimension", (60, 400), ["Carry-On Spinner", "Checked Suitcase", "Duffel Bag", "Garment Bag"])]),
    ("consumer electronics", "consumer electronics", 9,
     ["Wireless", "Portable", "Ultra-Slim", "Noise-Cancelling", "Smart", "High-Resolution", "Compact", "Pro"],
     [("smartphones", "storage", (150, 1300), ["Smartphone", "5G Phone", "Foldable Phone"]),
      ("laptops", "storage", (400, 2600), ["Laptop", "Ultrabook", "2-in-1 Laptop", "Gaming Laptop"]),
      ("wearable tech", "single", (40, 600), ["Smartwatch", "Fitness Tracker", "Smart Ring", "GPS Watch"]),
      ("headphones", "single", (20, 450), ["Over-Ear Headphones", "Earbuds", "Gaming Headset", "Bone Conduction Headphones"]),
      ("cameras", "single", (90, 2400), ["Mirrorless Camera", "Action Camera", "Instant Camera", "Camera Lens", "Dash Cam"]),
      ("tablets", "storage", (120, 1400), ["Tablet", "E-Reader", "Drawing Tablet"]),
      ("tv & video", "dimension", (150, 3000), ["4K TV", "Projector", "Streaming Stick", "Soundbar"]),
      ("computer accessories", "single", (8, 250), ["Mechanical Keyboard", "Wireless Mouse", "USB-C Hub", "Webcam", "Monitor Stand", "Portable SSD"])]),
    ("books", "books", 14,
     ["Bestselling", "Illustrated", "Annotated", "Award-Winning", "Revised", "Collected", "Complete", "Essential"],
     [("fiction", "format", (8, 35), ["Novel", "Mystery", "Thriller", "Short Story Collection", "Historical Novel"]),
      ("non-fiction", "format", (10, 45), ["Biography", "Memoir", "History", "Essay Collection", "Travel Guide"]),
      ("children's books", "format", (5, 25), ["Picture Book", "Bedtime Stories", "Activity Book", "First Reader"]),
      ("science fiction & fantasy", "format", (8, 30), ["Space Opera", "Epic Fantasy", "Dystopian Novel", "Time Travel Novel"]),
      ("business & money", "format", (12, 50), ["Leadership Guide", "Investing Handbook", "Startup Playbook", "Negotiation Guide"]),
      ("cookbooks", "format", (12, 45), ["Cookbook", "Baking Book", "Meal Prep Guide", "Vegetarian Cookbook"]),
      ("computers & technology", "format", (20, 80), ["Programming Guide", "System Design Handbook", "Data Science Primer", "Cloud Architecture Book"]),
      ("comics & graphic novels", "format", (8, 40), ["Graphic Novel", "Manga Volume", "Comic Anthology"])]),
    ("food", "food", 6,
     ["Organic", "Artisan", "Gluten-Free", "Single-Origin", "Cold-Pressed", "Small-Batch", "Roasted", "Premium"],
     [("snacks", "weight", (3, 25), ["Trail Mix", "Kettle Chips", "Granola Bars", "Dried Mango", "Rice Crackers"]),
      ("beverages", "pack", (4, 40), ["Sparkling Water", "Cold Brew Coffee", "Green Tea", "Kombucha", "Electrolyte Drink"]),
      ("dairy products", "weight", (3, 30), ["Aged Cheddar", "Greek Yogurt", "Butter", "Parmesan"]),
      ("pantry staples", "weight", (3, 35), ["Olive Oil", "Basmati Rice", "Pasta", "Honey", "Maple Syrup", "Sea Salt"]),
      ("coffee & tea", "weight", (6, 45), ["Whole Bean Coffee", "Ground Coffee", "Matcha Powder", "Loose Leaf Tea"])]),
    ("furniture", "furniture", 5,
     ["Mid-Century", "Solid Wood", "Modern", "Scandinavian", "Industrial", "Upholstered", "Minimalist", "Rustic"],
     [("living room furniture", "dimension", (80, 1800), ["Sofa", "Coffee Table", "TV Stand", "Accent Chair", "Bookshelf"]),
      ("bedroom furniture", "dimension", (60, 2000), ["Bed Frame", "Nightstand", "Dresser", "Wardrobe", "Mattress"]),
      ("office furniture", "dimension", (50, 1200), ["Standing Desk", "Office Chair", "Filing Cabinet", "Desk Organizer"]),
      ("outdoor furniture", "dimension", (60, 1500), ["Patio Set", "Hammock", "Adirondack Chair", "Garden Bench"]),
      ("kitchen & dining furniture", "dimension", (40, 1200), ["Dining Table", "Bar Stool", "Kitchen Cart", "Dining Chair Set"])]),
    ("home & kitchen", "home appliances", 9,
     ["Non-Stick", "Stainless Steel", "Stackable", "Dishwasher-Safe", "Ceramic", "Eco-Friendly", "Space-Saving", "Heavy-Duty"],
     [("cookware", "dimension", (15, 300), ["Frying Pan", "Dutch Oven", "Saucepan Set", "Wok", "Stock Pot"]),
      ("small appliances", "single", (25, 500), ["Air Fryer", "Blender", "Espresso Machine", "Rice Cooker", "Toaster Oven", "Electric Kettle"]),
      ("bedding", "dimension", (20, 300), ["Duvet Cover", "Sheet Set", "Pillow", "Weighted Blanket", "Mattress Topper"]),
      ("bath", "single", (8, 120), ["Bath Towel Set", "Shower Curtain", "Bath Mat", "Bathrobe"]),
      ("storage & organization", "dimension", (8, 150), ["Storage Bin", "Closet Organizer", "Drawer Divider", "Shoe Rack"]),
      ("home decor", "single", (10, 250), ["Wall Clock", "Table Lamp", "Throw Pillow", "Area Rug", "Picture Frame", "Scented Candle"]),
      ("vacuums & floor care", "single", (60, 800), ["Robot Vacuum", "Cordless Vacuum", "Steam Mop", "Carpet Cleaner"])]),
    ("beauty & personal care", "fashion", 7,
     ["Hydrating", "Fragrance-Free", "Vegan", "Long-Lasting", "Brightening", "Gentle", "Clinical-Strength", "Natural"],
     [("skin care", "volume", (8, 120), ["Moisturizer", "Serum", "Sunscreen", "Cleanser", "Eye Cream", "Toner"]),
      ("hair care", "volume", (6, 60), ["Shampoo", "Conditioner", "Hair Oil", "Styling Cream", "Hair Mask"]),
      ("makeup", "single", (6, 70), ["Lipstick", "Foundation", "Mascara", "Eyeshadow Palette", "Concealer"]),
      ("fragrance", "volume", (20, 250), ["Eau de Parfum", "Body Mist", "Cologne", "Solid Perfume"]),
      ("men's grooming", "single", (8, 150), ["Beard Trimmer", "Shaving Cream", "Electric Razor", "Aftershave Balm"])]),
    ("health & household", "food", 5,
     ["Daily", "Extra-Strength", "Unscented", "Family-Size", "Plant-Based", "Sugar-Free", "Advanced", "Value"],
     [("vitamins & supplements", "pack", (6, 70), ["Multivitamin", "Vitamin D3", "Omega-3", "Probiotic", "Magnesium"]),
      ("household supplies", "pack", (4, 50), ["Laundry Detergent", "Dish Soap", "Paper Towels", "Trash Bags", "All-Purpose Cleaner"]),
      ("medical supplies", "single", (5, 200), ["Thermometer", "Blood Pressure Monitor", "First Aid Kit", "Knee Brace"]),
      ("oral care", "pack", (3, 120), ["Electric Toothbrush", "Whitening Toothpaste", "Water Flosser", "Mouthwash"])]),
    ("toys & games", "books", 5,
     ["Educational", "Classic", "Collectible", "Interactive", "Wooden", "Deluxe", "Family", "STEM"],
     [("building toys", "single", (10, 300), ["Building Set", "Magnetic Tiles", "Marble Run", "Construction Kit"]),
      ("board games", "single", (12, 80), ["Strategy Game", "Party Game", "Cooperative Game", "Card Game", "Puzzle 1000 Pieces"]),
      ("dolls & action figures", "single", (8, 90), ["Action Figure", "Fashion Doll", "Plush Toy", "Dollhouse"]),
      ("outdoor play", "single", (15, 400), ["Scooter", "Water Blaster", "Trampoline", "Kids Bike"]),
      ("baby & toddler toys", "single", (6, 60), ["Stacking Rings", "Activity Cube", "Teething Toy", "Musical Toy"])]),
    ("sports & outdoors", "fashion", 6,
     ["Lightweight", "Waterproof", "Ergonomic", "Adjustable", "Breathable", "Insulated", "Foldable", "Rugged"],
     [("exercise & fitness", "single", (10, 900), ["Yoga Mat", "Adjustable Dumbbells", "Resistance Bands", "Exercise Bike", "Kettlebell"]),
      ("camping & hiking", "dimension", (15, 600), ["Tent", "Sleeping Bag", "Hiking Backpack", "Camping Stove", "Headlamp"]),
      ("cycling", "single", (10, 2500), ["Road Bike", "Bike Helmet", "Bike Lock", "Cycling Gloves", "Bike Light"]),
      ("team sports", "single", (10, 200), ["Soccer Ball", "Basketball", "Baseball Glove", "Tennis Racket"]),
      ("water sports", "single", (15, 900), ["Paddle Board", "Snorkel Set", "Wetsuit", "Swim Goggles"]),
      ("sports apparel", "apparel", (15, 150), ["Running Shorts", "Compression Leggings", "Training Jacket", "Sports Bra"])]),
    ("automotive", "consumer electronics", 3,
     ["Universal", "All-Weather", "Heavy-Duty", "Quick-Install", "OEM-Grade", "Portable", "Premium", "Rust-Proof"],
     [("car electronics", "single", (15, 600), ["Car Stereo", "Backup Camera", "Phone Mount", "Jump Starter"]),
      ("car care", "volume", (5, 80), ["Car Wax", "Interior Cleaner", "Microfiber Towels", "Tire Shine"]),
      ("tools & equipment", "single", (10, 300), ["Tire Inflator", "Socket Set", "Car Jack", "OBD2 Scanner"]),
      ("interior accessories", "single", (8, 150), ["Seat Cover", "Floor Mats", "Trunk Organizer", "Steering Wheel Cover"])]),
    ("pet supplies", "food", 4,
     ["Grain-Free", "Durable", "Orthopedic", "Washable", "Natural", "Calming", "Interactive", "Veterinarian-Approved"],
     [("dog supplies", "weight", (5, 200), ["Dry Dog Food", "Dog Bed", "Chew Toy", "Dog Leash", "Dog Treats"]),
      ("cat supplies", "weight", (4, 180), ["Cat Litter", "Cat Tree", "Wet Cat Food", "Scratching Post", "Cat Toy"]),
      ("fish & aquatic", "single", (5, 300), ["Aquarium Kit", "Fish Food", "Water Filter", "Aquarium Heater"]),
      ("small animals", "single", (5, 120), ["Hamster Cage", "Rabbit Hay", "Guinea Pig Bedding"])]),
    ("baby", "books", 3,
     ["Soft", "BPA-Free", "Hypoallergenic", "Convertible", "Lightweight", "Organic", "Adjustable", "Travel"],
     [("diapering", "pack", (8, 70), ["Diapers", "Baby Wipes", "Diaper Bag", "Changing Pad"]),
      ("nursery", "dimension", (30, 900), ["Crib", "Baby Monitor", "Rocking Chair", "Nursery Dresser"]),
      ("feeding", "single", (5, 250), ["Baby Bottle", "High Chair", "Bottle Warmer", "Bib Set"]),
      ("strollers & car seats", "single", (80, 1200), ["Stroller", "Car Seat", "Baby Carrier", "Travel System"])]),
    ("office products", "books", 3,
     ["Recycled", "Refillable", "Quick-Dry", "Ergonomic", "Professional", "Heavy-Duty", "Archival", "Compact"],
     [("writing supplies", "pack", (3, 60), ["Gel Pens", "Fountain Pen", "Highlighters", "Mechanical Pencils"]),
      ("paper products", "pack", (4, 50), ["Notebook", "Sticky Notes", "Printer Paper", "Planner"]),
      ("office electronics", "single", (30, 900), ["Laser Printer", "Document Scanner", "Label Maker", "Paper Shredder"]),
      ("desk accessories", "single", (5, 120), ["Desk Lamp", "Monitor Riser", "Desk Mat", "Cable Organizer"])]),
    ("tools & home improvement", "home appliances", 5,
     ["Cordless", "Brushless", "Professional", "Compact", "Heavy-Duty", "Precision", "Magnetic", "Weatherproof"],
     [("power tools", "single", (40, 600), ["Cordless Drill", "Circular Saw", "Impact Driver", "Angle Grinder", "Jigsaw"]),
      ("hand tools", "single", (8, 200), ["Screwdriver Set", "Claw Hammer", "Wrench Set", "Utility Knife", "Tape Measure"]),
      ("lighting & ceiling fans", "single", (15, 500), ["LED Bulbs", "Ceiling Fan", "Pendant Light", "Motion Sensor Light"]),
      ("electrical", "pack", (5, 150), ["Smart Plug", "Extension Cord", "Surge Protector", "Light Switch"]),
      ("hardware", "pack", (3, 80), ["Wall Anchors", "Cabinet Hinges", "Door Handle", "Shelf Brackets"])]),
    ("garden & outdoor", "furniture", 3,
     ["Weather-Resistant", "Solar-Powered", "Raised", "Self-Watering", "Galvanized", "Collapsible", "Ergonomic", "Native"],
     [("gardening", "single", (5, 300), ["Raised Garden Bed", "Pruning Shears", "Garden Hose", "Seed Starter Kit", "Planter"]),
      ("grills & outdoor cooking", "single", (40, 1500), ["Gas Grill", "Pellet Smoker", "Pizza Oven", "Grill Tool Set"]),
      ("outdoor decor", "single", (10, 300), ["String Lights", "Outdoor Rug", "Fire Pit", "Bird Feeder"]),
      ("lawn care", "single", (20, 900), ["Lawn Mower", "Leaf Blower", "String Trimmer", "Sprinkler"])]),
    ("musical instruments", "books", 2,
     ["Beginner", "Handcrafted", "Professional", "Portable", "Studio", "Vintage-Style", "Weighted", "Acoustic"],
     [("guitars", "single", (80, 2500), ["Acoustic Guitar", "Electric Guitar", "Bass Guitar", "Ukulele"]),
      ("keyboards & pianos", "single", (100, 3000), ["Digital Piano", "MIDI Keyboard", "Synthesizer"]),
      ("drums & percussion", "single", (30, 1500), ["Electronic Drum Kit", "Cajon", "Snare Drum", "Practice Pad"]),
      ("studio recording", "single", (30, 900), ["Audio Interface", "Condenser Microphone", "Studio Monitors", "Pop Filter"])]),
    ("video games", "consumer electronics", 3,
     ["Limited Edition", "Wireless", "Ergonomic", "RGB", "Pro", "Deluxe", "Rechargeable", "Low-Latency"],
     [("consoles", "storage", (200, 700), ["Game Console", "Handheld Console", "Retro Console"]),
      ("games", "format", (10, 70), ["Action Game", "Racing Game", "RPG", "Puzzle Game", "Sports Game"]),
      ("gaming accessories", "single", (10, 300), ["Controller", "Charging Dock", "Gaming Mouse", "Capture Card"])]),
    ("arts & crafts", "books", 2,
     ["Professional", "Non-Toxic", "Acid-Free", "Assorted", "Beginner", "Archival", "Water-Based", "Premium"],
     [("painting supplies", "pack", (5, 150), ["Acrylic Paint Set", "Watercolor Set", "Paint Brushes", "Canvas Panels"]),
      ("sewing & knitting", "pack", (4, 400), ["Sewing Machine", "Yarn Bundle", "Knitting Needles", "Fabric Bundle"]),
      ("scrapbooking", "pack", (4, 60), ["Sticker Set", "Washi Tape", "Scrapbook Album", "Craft Punch"])]),
    ("industrial & scientific", "home appliances", 1,
     ["Lab-Grade", "Calibrated", "Industrial", "ESD-Safe", "Precision", "Chemical-Resistant", "Digital", "Certified"],
     [("lab equipment", "single", (10, 1500), ["Digital Scale", "Microscope", "Magnetic Stirrer", "Pipette Set"]),
      ("safety equipment", "pack", (5, 200), ["Safety Glasses", "Work Gloves", "Respirator Mask", "Ear Protection"]),
      ("test & measurement", "single", (15, 900), ["Digital Multimeter", "Infrared Thermometer", "Laser Distance Meter"])]),
]

# オプション種類 → (値のリスト, 選ぶ個数の範囲, 連続区間か, SKU(色)の個数の範囲, 値ごとの価格倍率)
OPTIONS = {
    "apparel":   (["XS", "S", "M", "L", "XL", "XXL"], (3, 5), True, (2, 4), 0.0),
    "shoes":     (["230", "240", "250", "260", "270", "280", "290"], (4, 6), True, (1, 3), 0.0),
    "storage":   (["64GB", "128GB", "256GB", "512GB", "1TB"], (2, 3), True, (1, 3), 0.18),
    "volume":    (["30ml", "50ml", "100ml", "200ml", "500ml"], (1, 2), True, (1, 1), 0.6),
    "weight":    (["250g", "500g", "1kg", "2kg"], (1, 3), True, (1, 1), 0.7),
    "pack":      (["1 Pack", "2 Pack", "4 Pack", "12 Pack"], (1, 3), True, (1, 1), 0.8),
    "format":    (["Paperback", "Hardcover", "eBook"], (1, 3), False, (1, 1), 0.3),
    "dimension": (["Small", "Medium", "Large"], (1, 3), True, (1, 3), 0.35),
    "single":    ([""], (1, 1), True, (1, 3), 0.0),
}

SYLLABLES = ["ar", "bel", "cor", "da", "el", "fin", "gal", "ho", "is", "jun", "ka", "lu", "mer", "no", "or",
             "pa", "qui", "ro", "sol", "ta", "ul", "ve", "wen", "xa", "yo", "zen", "vi", "tri", "lo", "nex"]
BRAND_TAILS = ["", "", "", " Co.", " Labs", " Home", " & Sons", " Studio", " Works", " Goods"]

FEATURES = [
    "Designed for everyday use and built to last.",
    "Backed by a one-year limited warranty.",
    "Thoughtfully packaged with recyclable materials.",
    "Tested for quality and safety before shipping.",
    "Easy to clean and simple to maintain.",
    "A customer favorite for gifting.",
    "Made with responsibly sourced materials.",
    "Fits seamlessly into any routine.",
    "Includes everything you need to get started.",
    "Compact enough to take anywhere.",
]
REFUND = ["30 days", "30 days", "30 days", "14 days", "60 days", "90 days"]


def brand_name(rng: random.Random) -> str:
    n = rng.choice((2, 2, 3))
    word = "".join(rng.choice(SYLLABLES) for _ in range(n)).capitalize()
    return word + rng.choice(BRAND_TAILS)


def slugify(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


def size_sku_code(style: str, size: str, pos: int) -> str:
    """V17 の product.assign_size_sku_codes() と同じ規則 — DB 関数を数千万行に回さないためにここで作る。"""
    raw = size.strip()
    if raw == "":
        return style
    norm = re.sub(r"[^A-Z0-9]+", "-", raw.upper()).strip("-")
    return f"{style}-S{pos}" if norm == "" else f"{style}-{norm}"


def sku_prefix(category_name: str) -> str:
    """ProductService.skuPrefix と同じ規則。"""
    alnum = re.sub(r"[^A-Za-z0-9]", "", category_name or "").upper()
    return alnum[:3] if len(alnum) >= 3 else "PRD"


def read_csv(name: str) -> tuple[list[str], list[dict]]:
    path = SEED / name
    if not path.exists() or path.stat().st_size == 0:
        return [], []
    with path.open(encoding="utf-8", newline="") as fh:
        reader = csv.DictReader(fh)
        rows = list(reader)
        return (reader.fieldnames or []), rows


def classpath_images() -> dict[str, list[str]]:
    """バッチジョブが読む形式(images\\<プール>\\Image_N.jpg)の相対パス — CSV モード用。"""
    pools = {}
    if IMAGES.is_dir():
        for d in sorted(IMAGES.iterdir()):
            files = sorted(f.name for f in d.iterdir() if f.is_file()) if d.is_dir() else []
            if files:
                pools[d.name] = [f"images\\{d.name}\\{f}" for f in files]
    return pools


# ── 分類の準備 ────────────────────────────────────────────────────────────────

class Plan:
    """投入するカテゴリ · 小分類 · 色 · 画像プール。id は DB(またはシード CSV)の同じ名前を先に探す。"""

    def __init__(self, taxonomy: str):
        self.taxonomy = taxonomy
        self.categories: list[dict] = []      # {id, name, slug, new}
        self.subcats: list[dict] = []         # {id, name, slug, category_id, kind, price, nouns, new}
        self.depts: list[dict] = []           # {category, pool, weight, adjectives, subcats}
        self.color_ids: list[int] = []
        self.images: dict[str, list[str]] = {}
        self.seed_products: list[dict] = []

    def build(self, existing_cats: dict[str, int], existing_subs: dict[tuple[int, str], int],
              next_cat: int, next_sub: int):
        if self.taxonomy == "seed":
            return self._build_seed(existing_cats, existing_subs)
        for name, pool, weight, adjectives, subs in TAXONOMY:
            cid = existing_cats.get(name)
            if cid is None:
                cid, next_cat = next_cat, next_cat + 1
                self.categories.append({"id": cid, "name": name, "slug": slugify(name), "new": True})
            else:
                self.categories.append({"id": cid, "name": name, "slug": slugify(name), "new": False})
            dept = {"category_id": cid, "category_name": name, "pool": pool, "weight": weight,
                    "adjectives": adjectives, "subcats": []}
            for sname, kind, price, nouns in subs:
                sid = existing_subs.get((cid, sname))
                new = sid is None
                if new:
                    sid, next_sub = next_sub, next_sub + 1
                sc = {"id": sid, "name": sname, "slug": slugify(sname), "category_id": cid, "kind": kind,
                      "price": price, "nouns": nouns, "new": new}
                self.subcats.append(sc)
                dept["subcats"].append(sc)
            self.depts.append(dept)

    def _build_seed(self, existing_cats, existing_subs):
        _, cats = read_csv("categories.csv")
        _, subs = read_csv("subcategories.csv")
        _, self.seed_products = read_csv("products.csv")
        if not self.seed_products:
            sys.exit("ERROR: products.csv が空なので seed 分類では生成できません")
        for c in cats:
            self.categories.append({"id": int(c["category_id"]), "name": c["category_name"],
                                    "slug": c["slug"], "new": False})
        by_cat: dict[int, list[dict]] = {}
        for s in subs:
            sc = {"id": int(s["subcategory_id"]), "name": s["subcategory_name"], "slug": s["slug"],
                  "category_id": int(s["category_id"]), "kind": None, "new": False}
            self.subcats.append(sc)
            by_cat.setdefault(sc["category_id"], []).append(sc)
        self.seed_by_cat = by_cat

    def category_name(self, cid: int) -> str:
        return next((c["name"] for c in self.categories if c["id"] == cid), "")


# ── 生成 ─────────────────────────────────────────────────────────────────────

def rand_date(rng: random.Random, span_days: int = 730) -> str:
    # 日付を広く散らす — 一つの日付に集まると「新着順」ソート · パーティションプルーニングの効果を測れない(docs/09)。
    return (date.today() - timedelta(days=rng.randrange(span_days))).isoformat()


def popularity(rng: random.Random) -> int:
    # 販売数はロングテールだ — 大半は 0~数十、少数が数万。一様分布だと「売れた順」が意味をなさなくなる。
    return min(100_000, int(rng.paretovariate(1.25) * 4) - 4)


# 長い名前(--long-names)に付ける語 — 名前の部分一致(トライグラム GIN) · 一覧応答のサイズが実際の店のように重くなる(docs/83 §2.5)
LONG_NAME_WORDS = ["Premium", "Edition", "Collection", "Series", "Limited", "Signature", "Professional", "Deluxe", "Essential",
                   "Heritage", "Urban", "Outdoor", "Performance", "Comfort", "Seasonal", "Exclusive", "Original", "Advanced"]


class Generator:
    def __init__(self, plan: Plan, seed: int, skew: float = 0.0, skew_category: str | None = None, long_names: bool = False):
        self.plan = plan
        self.seed = seed
        if plan.taxonomy == "dept":
            self.weights = []
            for d in plan.depts:
                self.weights.append(d["weight"])
        self.brands_cache: dict[int, list[str]] = {}
        # 偏り(--skew) — 商品のその割合を一つの大分類に。0 なら乱数をそれ以上使わない(以前のデータと同じ商品 — 続きの投入が合う)。
        self.skew = skew
        self.long_names = long_names
        self.skew_dept = None
        if skew > 0:
            if plan.taxonomy != "dept":
                raise SystemExit("--skew は --taxonomy dept でのみ")
            if skew_category:
                hit = [d for d in plan.depts if d["category_name"].lower() == skew_category.lower()]
                if not hit:
                    raise SystemExit(f"--skew-category {skew_category!r} がない — "
                                     + ", ".join(d["category_name"] for d in plan.depts))
                self.skew_dept = hit[0]
            else:
                self.skew_dept = max(plan.depts, key=lambda d: d["weight"])

    def brands_for(self, cid: int, rng: random.Random) -> list[str]:
        # 大分類ごとにブランド 400 個 — ブランドフィルター · 集計のカーディナリティが現実的になる。
        if cid not in self.brands_cache:
            brng = random.Random(f"{self.seed}:brands:{cid}")
            self.brands_cache[cid] = sorted({brand_name(brng) for _ in range(500)})[:400]
        return self.brands_cache[cid]

    def chunk(self, start: int, count: int, pid0: int, sku0: int, size0: int, link0: int):
        """商品 [start, start+count) を作る。pid0 などは次に使う id。"""
        rng = random.Random(f"{self.seed}:{start}")
        out = {"product": [], "product_sku": [], "product_size": [], "product_subcategory": []}
        sku_id, size_id, link_id = sku0, size0, link0
        for i in range(count):
            pid = pid0 + i
            if self.plan.taxonomy == "dept":
                p, sc, kind = self._dept_product(rng, pid)
            else:
                p, sc, kind = self._seed_product(rng, pid, start + i)
            out["product"].append(p)
            out["product_subcategory"].append((link_id, pid, sc["id"]))
            link_id += 1

            values, pick, contiguous, nsku, step = OPTIONS[kind]
            n_opt = rng.randint(*pick)
            if contiguous:
                first = rng.randrange(0, len(values) - n_opt + 1)
                opts = values[first:first + n_opt]
            else:
                chosen = set(rng.sample(values, n_opt))
                opts = [v for v in values if v in chosen]
            base = p["_price"]
            prefix = sku_prefix(self.plan.category_name(p["category_id"]))
            for color in rng.sample(self.plan.color_ids, min(rng.randint(*nsku), len(self.plan.color_ids))):
                style = f"{prefix}-{sku_id:06d}"
                pool = self.plan.images.get(p["_pool"]) or next(iter(self.plan.images.values()), [])
                imgs = rng.sample(pool, min(len(pool), rng.randint(2, 4))) if pool else []
                discount = 0 if rng.random() < 0.7 else rng.randrange(5, 45, 5)
                out["product_sku"].append((sku_id, style, imgs, discount, popularity(rng), color, pid, rand_date(rng)))
                for pos, opt in enumerate(opts, start=1):
                    price = round(base * (1 + step * (pos - 1)), 2)
                    qty = 0 if rng.random() < 0.05 else rng.randrange(1, 300)
                    out["product_size"].append((size_id, opt, qty, f"{price:.2f}", sku_id, size_sku_code(style, opt, pos)))
                    size_id += 1
                sku_id += 1
        return out, (sku_id, size_id, link_id)

    def _dept_product(self, rng: random.Random, pid: int):
        if self.skew > 0 and rng.random() < self.skew:
            d = self.skew_dept
        else:
            d = rng.choices(self.plan.depts, weights=self.weights)[0]
        sc = rng.choice(d["subcats"])
        brand = rng.choice(self.brands_for(d["category_id"], rng))
        noun = rng.choice(sc["nouns"])
        adj = rng.choice(d["adjectives"])
        model = f"{rng.choice('ABCDEFGHJKLMNPRSTVXZ')}{rng.randrange(10, 999)}"
        name = f"{brand} {adj} {noun} {model}"
        if self.long_names:
            # 前半(ブランド · 形容詞 · 名詞 · モデル)はそのまま — 名前検索語(browse の NAME_TERMS)が引き続き当たる。180 文字以内(name · slug 255)
            name = (name + " " + " ".join(rng.sample(LONG_NAME_WORDS, rng.randint(8, 12)))
                    + " - " + rng.choice(FEATURES))[:180].rstrip()
        lo, hi = sc["price"]
        # 価格は対数一様 — 安い商品が多く高い商品が少ない
        price = round(lo * (hi / lo) ** rng.random(), 2)
        desc = (f"{adj} {noun.lower()} by {brand} from our {sc['name']} collection. "
                + " ".join(rng.sample(FEATURES, rng.randint(2, 4))))
        return ({
            "product_id": pid,
            "name": name,
            "description": desc[:1000],
            "brand": brand,
            "slug": f"{slugify(name)}-{pid}",
            "category_id": d["category_id"],
            "refundpolicy": rng.choice(REFUND),
            "rating": round(min(5.0, max(1.0, rng.triangular(1.0, 5.0, 4.4))), 1),
            "shipping": "0.00" if rng.random() < 0.6 else f"{rng.choice((2.99, 3.99, 4.99, 6.99, 9.99)):.2f}",
            "createdat": rand_date(rng),
            "_price": price,
            "_pool": d["pool"],
        }, sc, sc["kind"])

    def _seed_product(self, rng: random.Random, pid: int, i: int):
        tpl = self.plan.seed_products[i % len(self.plan.seed_products)]
        cid = int(tpl["category_id"])
        pool = self.plan.seed_by_cat.get(cid) or self.plan.subcats
        sc = rng.choice(pool)
        cat = self.plan.category_name(cid)
        return ({
            "product_id": pid,
            "name": f'{tpl["name"]} #{pid}',
            "description": tpl["description"],
            "brand": tpl["brand"],
            "slug": f'{tpl["slug"]}-{pid}',
            "category_id": cid,
            "refundpolicy": tpl["refund_policy"],
            "rating": tpl["rating"],
            "shipping": tpl["shipping"],
            "createdat": rand_date(rng),
            "_price": round(rng.uniform(5, 200), 2),
            "_pool": cat,
        }, sc, "apparel" if cat == "fashion" else "single")


# ── 出力: PostgreSQL COPY ────────────────────────────────────────────────────

def pg_array(items: list[str]) -> str:
    """text[] リテラル。バックスラッシュ(Windows のパス)と引用符は配列の中でエスケープする。"""
    return "{" + ",".join('"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"' for s in items) + "}"


COLUMNS = {
    "product": ["product_id", "name", "description", "brand", "slug", "category_id", "refundpolicy",
                "rating", "shipping", "createdat", "version", "status"],
    "product_sku": ["skuproduct_id", "sku", "images", "discount", "sold", "color_id", "product_id",
                    "createdat", "version"],
    "product_size": ["size_id", "size", "quantity", "price", "skuproduct_id", "sku_code", "version"],
    "product_subcategory": ["proc_subcategory_id", "product_id", "subcategory_id", "version"],
}


# 空文字を NULL ではなく '' で入れる列 — CSV COPY は引用符のない空欄を NULL と読む。
# 🐛 単一サイズ商品("single")のサイズは "" なのに NULL で入り、カート追加が getSize().equals(...) の NPE ですべて失敗した
#    (2026-10-18 order 負荷測定、docs/83 §5)。シードバッチ(CSV → JPA)は '' で入れる — 同じ形で。
NOT_NULL = {"product_size": ["size"]}


def copy_rows(cur, table: str, rows) -> int:
    buf = io.StringIO()
    w = csv.writer(buf)
    n = 0
    for r in rows:
        w.writerow(r)
        n += 1
    buf.seek(0)
    force = f", FORCE_NOT_NULL ({','.join(NOT_NULL[table])})" if table in NOT_NULL else ""
    cur.copy_expert(f"COPY product.{table} ({','.join(COLUMNS[table])}) FROM STDIN WITH (FORMAT csv{force})", buf)
    return n


def pg_rows(table: str, rows):
    if table == "product":
        for p in rows:
            yield [p["product_id"], p["name"], p["description"], p["brand"], p["slug"], p["category_id"],
                   p["refundpolicy"], p["rating"], p["shipping"], p["createdat"], 0, "ACTIVE"]
    elif table == "product_sku":
        for sid, sku, imgs, disc, sold, color, pid, created in rows:
            yield [sid, sku, pg_array(imgs), disc, sold, color, pid, created, 0]
    elif table == "product_size":
        for r in rows:
            yield [*r, 0]
    else:
        for r in rows:
            yield [*r, 0]


def check_placeholder(url: str) -> str:
    """プレースホルダー画像のアドレス — 同一オリジンのパス(/…)または http(s)。カート · 注文行の image が varchar(255) なのでその中に。"""
    if not (url.startswith("/") or re.match(r"^https?://", url)):
        sys.exit("ERROR: --placeholder-image は /パス または http(s):// アドレスでなければならない")
    if len(url) > 255 or re.search(r'[\s,"\\{}]', url):
        sys.exit("ERROR: --placeholder-image は 255文字以下, 空白 · カンマ · 引用符 · バックスラッシュ · 波括弧なしで")
    return url


class PgSink:
    def __init__(self, dsn: str, placeholder: str | None = None):
        try:
            import psycopg2
        except ImportError:
            sys.exit("ERROR: --copy には psycopg2 が必要です  (pip install psycopg2-binary)")
        self.conn = psycopg2.connect(dsn)
        self.conn.autocommit = False
        self.placeholder = placeholder
        # フィルタキー(catalog V31) — SKU · サイズを入れて消すたびにその商品を数え直すトリガーをこのセッションでは切る(COPY 数千万行が行ごとに
        # 商品を書き直すことになる)。入れた束は write() が一度に埋める、purge は商品ごと消すので数えるものがない。
        with self.conn.cursor() as cur:
            cur.execute("SELECT set_config('product.filter_keys_trigger', 'off', false)")
            cur.execute("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' "
                        "AND table_name = 'product' AND column_name = 'filter_keys'")
            self.filter_keys = cur.fetchone()[0] == 1
            # 価格範囲(catalog V34)も同じ — トリガーを切り、write() が束ごとに一度に埋める。
            cur.execute("SELECT set_config('product.price_range_trigger', 'off', false)")
            cur.execute("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'product' "
                        "AND table_name = 'product' AND column_name = 'min_price'")
            self.price_range = cur.fetchone()[0] == 1
        self.conn.commit()

    def scalar(self, sql: str, args=()):
        with self.conn.cursor() as cur:
            cur.execute(sql, args)
            row = cur.fetchone()
        self.conn.commit()
        return row[0] if row else None

    def rows(self, sql: str, args=()):
        with self.conn.cursor() as cur:
            cur.execute(sql, args)
            out = cur.fetchall()
        self.conn.commit()
        return out

    def prepare(self, plan: Plan, offset: int):
        """同じ名前のカテゴリ · 小分類を探し、なければ作る。色 · 画像 URL は DB にあるものを使う。"""
        cats = {name: cid for cid, name in self.rows("SELECT category_id, category_name FROM product.category")}
        subs = {(cid, name): sid for sid, cid, name in
                self.rows("SELECT subcategory_id, category_id, subcategory_name FROM product.subcategory")}
        next_cat = (self.scalar("SELECT coalesce(max(category_id), 0) FROM product.category") or 0) + 1
        next_sub = (self.scalar("SELECT coalesce(max(subcategory_id), 0) FROM product.subcategory") or 0) + 1
        plan.build(cats, subs, next_cat, next_sub)

        plan.color_ids = [r[0] for r in self.rows("SELECT color_id FROM product.product_color ORDER BY color_id")]
        if not plan.color_ids and self.placeholder:
            plan.color_ids = self.seed_colors()
        if not plan.color_ids:
            sys.exit("ERROR: product.product_color が空だ — シードのバッチジョブを先に一度回す(色 · 画像 URL を作る)。\n"
                     "       画像ストレージ(S3)のない環境(デモ)なら --placeholder-image で色をシード CSV から入れる")

        # 画像はシードバッチが S3 にアップロードした URL を大分類(画像プール)別に再利用する。以前の --copy は CSV の
        # クラスパスのパス(images\food\…)をそのまま入れて、画面で画像がすべて壊れた。
        found: dict[str, set[str]] = {}
        for cname, url in self.rows(
                "SELECT c.category_name, u FROM product.product_sku k "
                "JOIN product.product p ON p.product_id = k.product_id "
                "JOIN product.category c ON c.category_id = p.category_id, unnest(k.images) u "
                "WHERE p.product_id <= %s LIMIT 5000", (offset,)):
            if url:
                found.setdefault(cname, set()).add(url)
        plan.images = {k: sorted(v) for k, v in found.items()}
        if not plan.images and self.placeholder:
            # プール一つ — Generator は大分類のプールがなければ最初のプールを使う。SKU ごとにこの一枚。
            print(f"  既存の商品画像 URL がない — すべての SKU にプレースホルダー画像({self.placeholder})")
            plan.images = {"placeholder": [self.placeholder]}
        if not plan.images:
            print("  ! 既存の商品画像 URL がない — クラスパスのパスを入れる(画面で画像が見えない)。\n"
                  "    シードのバッチジョブを先に回せばその URL を再利用する。ストレージがなければ --placeholder-image.", file=sys.stderr)
            plan.images = classpath_images()

        with self.conn.cursor() as cur:
            for c in plan.categories:
                if c["new"]:
                    cur.execute("INSERT INTO product.category (category_id, category_name, slug, createdat, version) "
                                "VALUES (%s, %s, %s, now(), 0) ON CONFLICT (category_id) DO NOTHING",
                                (c["id"], c["name"], c["slug"]))
            for s in plan.subcats:
                if s["new"]:
                    cur.execute("INSERT INTO product.subcategory (subcategory_id, subcategory_name, slug, category_id, "
                                "createdat, version) VALUES (%s, %s, %s, %s, now(), 0) ON CONFLICT (subcategory_id) DO NOTHING",
                                (s["id"], s["name"], s["slug"], s["category_id"]))
        self.conn.commit()
        new_c = sum(c["new"] for c in plan.categories)
        new_s = sum(s["new"] for s in plan.subcats)
        print(f"  カテゴリ {len(plan.categories)}件(新規 {new_c}) · 小分類 {len(plan.subcats)}件(新規 {new_s}) · "
              f"色 {len(plan.color_ids)}件 · 画像プール {len(plan.images)}件")

    def seed_colors(self) -> list[int]:
        """シード CSV の色(509 個)をそのまま入れる — 見本画像はプレースホルダー画像。シードバッチジョブなしで投入する道(デモ)。

        🐛 以前: 画像ストレージがないデモクラスターではシードバッチジョブが S3 書き込み点検で止まり、この生成器は色が
           なくて止まった — 商品を入れる方法がなかった(2026-10-17)。
        """
        _, colors = read_csv("product_colors.csv")
        if not colors:
            sys.exit("ERROR: product_colors.csv が空だ")
        with self.conn.cursor() as cur:
            for c in colors:
                cur.execute("INSERT INTO product.product_color (color_id, color, colorimage, createdat, version) "
                            "VALUES (%s, %s, %s, now(), 0) ON CONFLICT (color_id) DO NOTHING",
                            (int(c["color_id"]), c["color"], self.placeholder))
        self.conn.commit()
        print(f"  色 {len(colors)}件をシード CSV から入れた(見本画像 = プレースホルダー)")
        return [r[0] for r in self.rows("SELECT color_id FROM product.product_color ORDER BY color_id")]

    def resume_point(self, lo: int, hi: int):
        """[lo, hi] の範囲にすでに入った商品があればその次から。バッチは一トランザクションなので商品があればそのバッチは完全だ。"""
        last = self.scalar("SELECT max(product_id) FROM product.product WHERE product_id BETWEEN %s AND %s", (lo, hi))
        if last is None:
            return None
        sku = self.scalar("SELECT max(skuproduct_id) FROM product.product_sku WHERE product_id BETWEEN %s AND %s", (lo, hi))
        size = self.scalar("SELECT max(s.size_id) FROM product.product_size s WHERE s.skuproduct_id = %s", (sku,))
        link = self.scalar("SELECT max(proc_subcategory_id) FROM product.product_subcategory "
                           "WHERE product_id BETWEEN %s AND %s", (lo, hi))
        return last, sku, size, link

    def write(self, data: dict):
        with self.conn.cursor() as cur:
            for t in ("product", "product_subcategory", "product_sku", "product_size"):
                copy_rows(cur, t, pg_rows(t, data[t]))
            if self.filter_keys and data["product"]:
                # トリガーを切った代わりにこの束のフィルタキーを一文で(V31 の product_filter_keys と同じキー)
                ids = [p["product_id"] for p in data["product"]]
                cur.execute("UPDATE product.product SET filter_keys = product.product_filter_keys(product_id) "
                            "WHERE product_id BETWEEN %s AND %s", (min(ids), max(ids)))
            if self.price_range and data["product"]:
                # トリガーを切った代わりにこの束の価格範囲を 1 文で(V34 の product.shown_price と同じ式)
                ids = [p["product_id"] for p in data["product"]]
                cur.execute("UPDATE product.product p SET min_price = r.lo, max_price = r.hi FROM ("
                            "SELECT s.product_id, min(product.shown_price(z.price, s.discount)) AS lo, "
                            "max(product.shown_price(z.price, s.discount)) AS hi FROM product.product_sku s "
                            "JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id "
                            "WHERE s.product_id BETWEEN %s AND %s AND z.price IS NOT NULL GROUP BY s.product_id) r "
                            "WHERE p.product_id = r.product_id", (min(ids), max(ids)))
        self.conn.commit()

    def finish(self):
        self.conn.autocommit = True
        with self.conn.cursor() as cur:
            # ID 列のシーケンスを入れた id の後ろへ — そうしないと管理者が商品を登録するうちにいつか id が衝突する。
            for table, col in (("product", "product_id"), ("product_sku", "skuproduct_id"),
                               ("product_size", "size_id"), ("product_subcategory", "proc_subcategory_id"),
                               ("category", "category_id"), ("subcategory", "subcategory_id"),
                               ("product_color", "color_id")):
                cur.execute(f"SELECT pg_get_serial_sequence('product.{table}', '{col}')")
                seq = cur.fetchone()[0]
                if seq:
                    cur.execute(f"SELECT setval('{seq}', greatest((SELECT coalesce(max({col}), 1) FROM product.{table}), "
                                f"(SELECT last_value FROM {seq})))")
            # SKU コード番号のシーケンスも — アプリが作るコードが生成器のコードと重ならないように(それでもアプリは存在チェックをする)。
            cur.execute("SELECT setval('product.product_sku_seq', greatest((SELECT coalesce(max(skuproduct_id), 1) "
                        "FROM product.product_sku), (SELECT last_value FROM product.product_sku_seq)))")
            for t in ("product", "product_sku", "product_size", "product_subcategory"):
                cur.execute(f"ANALYZE product.{t}")
            print("  シーケンス補正 · ANALYZE 完了")
            cur.execute("""
                SELECT c.relname, c.reltuples::bigint, pg_total_relation_size(c.oid), pg_relation_size(c.oid)
                  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = 'product' AND c.relkind = 'r'
                   AND c.relname IN ('product', 'product_sku', 'product_size', 'product_subcategory')
                 ORDER BY 3 DESC""")
            total = 0
            for name, rows, tot, heap in cur.fetchall():
                total += tot
                print(f"    {name:<20} {rows:>13,}行  表 {heap / 2**30:7.2f} GiB  インデックス込み {tot / 2**30:7.2f} GiB")
            print(f"    {'合計':<20} {'':>16}  {total / 2**30:28.2f} GiB")
        self.conn.close()

    def purge(self, lo: int, hi: int):
        """生成範囲だけを消す — 子から。大きな範囲はまとめて(長いトランザクション一つで WAL が爆発しないように)。"""
        step = 200_000
        total = 0
        started = time.monotonic()
        with self.conn.cursor() as cur:
            for a in range(lo, hi + 1, step):
                b = min(hi, a + step - 1)
                t0 = time.monotonic()
                cur.execute("DELETE FROM product.product_size s USING product.product_sku k "
                            "WHERE s.skuproduct_id = k.skuproduct_id AND k.product_id BETWEEN %s AND %s", (a, b))
                cur.execute("DELETE FROM product.product_sku WHERE product_id BETWEEN %s AND %s", (a, b))
                # スペック · 問答(ops/69 details が入れる — 商品の FK の子): 先に消さないと商品の削除が FK で失敗する
                cur.execute("DELETE FROM product.product_details WHERE product_id BETWEEN %s AND %s", (a, b))
                cur.execute("DELETE FROM product.product_qa WHERE product_id BETWEEN %s AND %s", (a, b))
                cur.execute("DELETE FROM product.product_subcategory WHERE product_id BETWEEN %s AND %s", (a, b))
                cur.execute("DELETE FROM product.product WHERE product_id BETWEEN %s AND %s", (a, b))
                total += cur.rowcount
                self.conn.commit()
                # バッチごとに出力する — 🐛 以前は終わるまで何も出力せず止まったのと区別できなかった(catalog V22 以前はバッチ一つが数時間)
                print(f"  id {a:,} ~ {b:,} 削除 — 商品 {cur.rowcount:,}件 · {time.monotonic() - t0:.0f}秒"
                      f"(累計 {total:,}件 · {time.monotonic() - started:.0f}秒)", flush=True)
        print(f"  商品 {total:,}個とその SKU · サイズ · 連結 · スペック · 問答を消した。領域は VACUUM の後で再利用される"
              f"(ディスクに返してもらうには VACUUM FULL — 表をロックする)。")
        self.conn.close()


# ── 出力: CSV(バッチジョブ用) ─────────────────────────────────────────────────────

class CsvSink:
    """バッチジョブ(BatchConfig)が読む列の順序そのまま。sku_code はバッチの最後の段階(DB 関数)が埋める。"""

    HEADERS = {
        "products": ["product_id", "name", "description", "brand", "slug", "category_id", "refund_policy",
                     "rating", "shipping", "created_at"],
        "product_skus": ["skuproduct_id", "sku", "images", "discount", "sold", "color_id", "product_id", "created_at"],
        "product_sizes": ["size_id", "size", "quantity", "price", "skuproduct_id"],
        "product_subcategories": ["id", "product_id", "subcategory_id"],
    }

    def __init__(self, outdir: Path):
        self.outdir = outdir
        outdir.mkdir(parents=True, exist_ok=True)
        self.files = {}
        self.writers = {}
        for name, header in self.HEADERS.items():
            fh = (outdir / f"{name}.csv").open("w", encoding="utf-8", newline="")
            self.files[name] = fh
            self.writers[name] = csv.writer(fh)
            self.writers[name].writerow(header)

    def prepare(self, plan: Plan, offset: int):
        ch, cats = read_csv("categories.csv")
        sh, subs = read_csv("subcategories.csv")
        colh, colors = read_csv("product_colors.csv")
        plan.build({c["category_name"]: int(c["category_id"]) for c in cats},
                   {(int(s["category_id"]), s["subcategory_name"]): int(s["subcategory_id"]) for s in subs},
                   max((int(c["category_id"]) for c in cats), default=0) + 1,
                   max((int(s["subcategory_id"]) for s in subs), default=0) + 1)
        plan.color_ids = [int(c["color_id"]) for c in colors] or [1]
        plan.images = classpath_images()
        today = date.today().isoformat()
        with (self.outdir / "categories.csv").open("w", encoding="utf-8", newline="") as fh:
            w = csv.writer(fh)
            w.writerow(ch or ["category_id", "category_name", "slug", "created_at"])
            for c in cats:
                w.writerow([c["category_id"], c["category_name"], c["slug"], c["created_at"]])
            for c in plan.categories:
                if c["new"]:
                    w.writerow([c["id"], c["name"], c["slug"], today])
        with (self.outdir / "subcategories.csv").open("w", encoding="utf-8", newline="") as fh:
            w = csv.writer(fh)
            w.writerow(sh or ["subcategory_id", "subcategory_name", "slug", "category_id", "created_at"])
            for s in subs:
                w.writerow([s["subcategory_id"], s["subcategory_name"], s["slug"], s["category_id"], s["created_at"]])
            for s in plan.subcats:
                if s["new"]:
                    w.writerow([s["id"], s["name"], s["slug"], s["category_id"], today])
        with (self.outdir / "product_colors.csv").open("w", encoding="utf-8", newline="") as fh:
            w = csv.DictWriter(fh, fieldnames=colh)
            w.writeheader()
            w.writerows(colors)
        # バッチジョブが読むがシードが空のファイル — ヘッダーだけ
        for name, cols in (("product_details", ["pdetail_id", "name", "value", "product_id", "created_at"]),
                           ("product_qas", ["qa_id", "question", "answer", "product_id", "created_at"])):
            (self.outdir / f"{name}.csv").write_text(",".join(cols) + "\n", encoding="utf-8")

    def write(self, data: dict):
        w = self.writers
        for p in data["product"]:
            w["products"].writerow([p["product_id"], p["name"], p["description"], p["brand"], p["slug"],
                                    p["category_id"], p["refundpolicy"], p["rating"], p["shipping"], p["createdat"]])
        for sid, sku, imgs, disc, sold, color, pid, created in data["product_sku"]:
            w["product_skus"].writerow([sid, sku, ",".join(imgs), disc, sold, color, pid, created])
        for size_id, size, qty, price, sku_id, _code in data["product_size"]:
            w["product_sizes"].writerow([size_id, size, qty, price, sku_id])
        for link in data["product_subcategory"]:
            w["product_subcategories"].writerow(link)

    def finish(self):
        for fh in self.files.values():
            fh.close()
        for name in self.HEADERS:
            print(f"  {name}.csv  {(self.outdir / f'{name}.csv').stat().st_size / 2**20:,.1f} MiB")


# ── 容量の推定 ────────────────────────────────────────────────────────────────

# ローカルの PostgreSQL 16 に dept 分類で 50 万個を入れて測った値(docs/19 §5.1、2026-10-01)。インデックスがある状態で入れた —
# 本番と同じ条件なのでインデックスの断片化まで含まれている。バイトはテーブル + インデックス(14 個)だ。
MEASURED = {
    "rows_per_product": {"product_sku": 1.70, "product_size": 3.02, "product_subcategory": 1.0},
    "bytes_per_product": 2_108,
    "products_per_sec": 3_000,     # 4 コア x86 · synchronous_commit=off。本番ノード · 既定設定なら 3~5 倍で見積もる
}
# Elasticsearch は測っていない — ドキュメント(ProductDocument: 名前 · 説明 · ブランドの多重フィールド + nested skus · subcategories)
# 元の JSON 約 0.7KB にインデックスのオーバーヘッドを足した推定範囲だ。
ES_BYTES_PER_PRODUCT = (1_000, 1_600)


def estimate(n: int):
    r = MEASURED["rows_per_product"]
    gib = n * MEASURED["bytes_per_product"] / 2**30
    es_lo, es_hi = (n * b / 2**30 for b in ES_BYTES_PER_PRODUCT)
    hours = n / MEASURED["products_per_sec"] / 3600
    print(f">>> 推定 — 商品 {n:,}件 (dept 分類)")
    print(f"    product             {n:>14,}行")
    for t in ("product_sku", "product_size", "product_subcategory"):
        print(f"    {t:<19} {int(n * r[t]):>14,}行")
    print(f"    PostgreSQL 表 + インデックス    約 {gib:,.1f} GiB  (実測ベース)")
    print(f"    投入中の WAL の余裕まで        ディスク 約 {gib * 1.5:,.0f} GiB の空きが必要")
    print(f"    Elasticsearch 再インデックス後 約 {es_lo:,.0f} ~ {es_hi:,.0f} GiB  (推定, レプリカ 0)")
    print(f"    投入時間                        約 {hours:,.1f}時間(4コア実測) — 本番ノードなら {hours * 3:,.1f} ~ {hours * 5:,.1f}時間")
    return gib


# ── エントリーポイント ───────────────────────────────────────────────────────────────────

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--products", type=int, default=10000, help="生成する商品数 (既定 10000)")
    ap.add_argument("--taxonomy", choices=("dept", "seed"), default="dept",
                    help="dept = 内蔵の百貨店式分類(既定), seed = シード CSV テンプレートの増殖(以前の動作)")
    ap.add_argument("--out", type=Path, help="CSV 出力ディレクトリ(バッチジョブ用 — 少量のみ)")
    ap.add_argument("--copy", metavar="DSN", help="PostgreSQL DSN — COPY で直接投入")
    ap.add_argument("--id-offset", type=int, default=1_000_000,
                    help="id の開始値。既存データと衝突しないよう大きく取る (既定 1000000)")
    ap.add_argument("--chunk", type=int, default=20_000, help="一度に作ってコミットする商品数 (既定 20000)")
    ap.add_argument("--seed", type=int, default=42, help="乱数シード — 再現可能なデータセット")
    ap.add_argument("--resume", action="store_true", help="--copy: この範囲にすでに入った分の次から続ける")
    ap.add_argument("--purge", action="store_true", help="--copy: この範囲(--id-offset, --products)の生成データを消す")
    ap.add_argument("--placeholder-image", metavar="URL",
                    help="--copy: 画像ストレージのない環境(デモ)用 — 色が空ならシード CSV から入れ, "
                         "既存の商品画像がなければすべての SKU 画像をこのアドレスに(例: /logo512.png — フロントが配信するファイル)")
    ap.add_argument("--skew", type=float, default=0.0,
                    help="商品のこの比率(0 ~ 1)を一つの大分類に寄せる(docs/83 §2.5) — 続きの投入(--resume)は同じ値で")
    ap.add_argument("--skew-category", metavar="NAME", help="--skew の大分類名(既定: 重みが最大のもの)")
    ap.add_argument("--long-names", action="store_true", help="名前に修飾語を足して 100 ~ 180文字に — 続きの投入は同じ値で")
    ap.add_argument("--estimate", action="store_true", help="行数 · 容量だけを見せて終わる")
    ap.add_argument("--yes", action="store_true", help="百万件以上 · --purge を確認せずに進める")
    args = ap.parse_args()
    if not 0.0 <= args.skew <= 1.0:
        ap.error("--skew は 0 ~ 1")
    if args.skew_category and args.skew <= 0:
        ap.error("--skew-category は --skew と一緒に")

    if args.estimate:
        estimate(args.products)
        return
    if not args.out and not args.copy:
        ap.error("--out, --copy, --estimate のうち一つは必要です")
    if (args.resume or args.purge or args.placeholder_image) and not args.copy:
        ap.error("--resume · --purge · --placeholder-image は --copy と一緒に")
    if args.placeholder_image:
        check_placeholder(args.placeholder_image)
    if args.out and args.products > 200_000:
        print("  ! CSV + バッチジョブは JPA で一行ずつ入れ SKU ごとに画像を上げる — 20万件を超えたら --copy を使う", file=sys.stderr)

    lo, hi = args.id_offset + 1, args.id_offset + args.products
    if args.purge:
        if not args.yes:
            sys.exit(f"商品 id {lo:,} ~ {hi:,} とその SKU · サイズ · 紐付けを消す。確認したら --yes を付けて再度。")
        PgSink(args.copy).purge(lo, hi)
        return
    if args.products >= 1_000_000 and not args.yes:
        estimate(args.products)
        sys.exit("\n百万件以上だ。上の容量を確認したら --yes を付けて再実行する。")

    plan = Plan(args.taxonomy)
    sink = PgSink(args.copy, args.placeholder_image) if args.copy else CsvSink(args.out)
    print(f">>> 準備 ({args.taxonomy} 分類)")
    sink.prepare(plan, args.id_offset)
    if not plan.color_ids:
        sys.exit("ERROR: 色がない")

    start, pid, sku, size, link = 0, lo, lo, lo, lo
    if args.copy:
        point = sink.resume_point(lo, hi)
        if point and not args.resume:
            sys.exit(f"ERROR: id {lo:,} ~ {hi:,} にすでに商品がある — 続けて入れるなら --resume, 消すなら --purge")
        if point:
            last, s, z, l = point
            start = last - lo + 1
            pid, sku, size, link = last + 1, (s or lo - 1) + 1, (z or lo - 1) + 1, (l or lo - 1) + 1
            print(f"  続きから — 商品 {start:,}件がすでにある。id {pid:,} から")

    gen = Generator(plan, args.seed, args.skew, args.skew_category, args.long_names)
    t0 = time.time()
    rows = 0
    done = start
    print(f">>> 生成 · 投入: 商品 {args.products:,}件 (id {lo:,} ~ {hi:,}, バッチ {args.chunk:,})")
    while done < args.products:
        n = min(args.chunk, args.products - done)
        data, (sku, size, link) = gen.chunk(done, n, pid, sku, size, link)
        sink.write(data)
        rows += sum(len(v) for v in data.values())
        done += n
        pid += n
        el = time.time() - t0
        rate = (done - start) / el if el else 0
        eta = (args.products - done) / rate if rate else 0
        print(f"\r  {done:>12,} / {args.products:,}  {rate:,.0f} 商品/秒  残り時間 約 {eta / 60:,.0f}分   ",
              end="", flush=True)
    print(f"\n  {rows:,}行 · {(time.time() - t0) / 60:,.1f}分")
    sink.finish()

    print("\n>>> 次の段階")
    if args.out:
        print(f"    バッチジョブはクラスパスの csv/ を読む — catalog-service/src/main/resources/csv/ を {args.out} のファイルに")
        print("    差し替えてビルドする(シードの原本は別に保管)。バッチの最後の段階がサイズ別の SKU コードを埋める。")
    print("    検索が Elasticsearch モード(SEARCH_ENGINE=es)なら再インデックスが必要:  ./ops/03-enable-es-search.sh")
    print("    負荷測定:  ./ops/14-load-test.sh")
    print(f"    終わったら消す:  {sys.argv[0]} --products {args.products} --id-offset {args.id_offset} --copy … --purge --yes")


if __name__ == "__main__":
    main()
