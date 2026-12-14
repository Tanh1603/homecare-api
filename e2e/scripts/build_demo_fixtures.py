#!/usr/bin/env python3
"""Builds frozen catalog-snapshot.json and demo-business-seed.json from Firecrawl-collected
verified public Vietnamese appliance facts + rich synthetic HomeCare demo business data.

Deterministic: running this script produces identical logical keys, SKUs, and structure.
Never calls Firecrawl at runtime; Firecrawl facts are frozen with explicit provenance.
"""

from __future__ import annotations

import json
import struct
import zlib
from pathlib import Path
from typing import Any

COLLECTED_AT = "2026-12-14T10:00:00Z"
DATASET_VERSION = "1.0.0"

# Verified public Vietnamese models collected via Firecrawl MCP (2026-12-14)
VERIFIED_PUBLIC_MODELS: list[dict[str, Any]] = [
    # --- AC (Máy lạnh) ---
    {
        "key": "ac-daikin-atkc25uavmv",
        "brand": "Daikin",
        "model": "ATKC25UAVMV",
        "name": "Máy lạnh Daikin Inverter 1 HP ATKC25UAVMV",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "coolingOnly": True, "refrigerant": "R32"},
        "referencePriceVnd": 10990000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/duoi-cai-nong-oi-buc-len-den-40-do-nen-mua-dieu-ho-989810",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-daikin-ftkz25vvmv",
        "brand": "Daikin",
        "model": "FTKZ25VVMV",
        "name": "Máy lạnh Daikin Inverter 1 HP FTKZ25VVMV",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "wifi": True, "refrigerant": "R32"},
        "referencePriceVnd": 14990000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/duoi-cai-nong-oi-buc-len-den-40-do-nen-mua-dieu-ho-989810",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-daikin-fthf35ravmv",
        "brand": "Daikin",
        "model": "FTHF35RAVMV",
        "name": "Máy lạnh 2 chiều Daikin Inverter 1.5 HP FTHF35RAVMV",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.5, "inverter": True, "twoWay": True, "refrigerant": "R32"},
        "referencePriceVnd": 13890000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh/daikin-fthf35ravmv-vs-panasonic-cu-cs-xu9xkh-8",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-daikin-atkb25zvmv",
        "brand": "Daikin",
        "model": "ATKB25ZVMV",
        "name": "Máy lạnh Daikin Inverter 1 HP ATKB25ZVMV",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "humidityControl": True, "refrigerant": "R32"},
        "referencePriceVnd": 9890000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-panasonic-xu9xkh8",
        "brand": "Panasonic",
        "model": "CU/CS-XU9XKH-8",
        "name": "Máy lạnh Panasonic Inverter 1 HP CU/CS-XU9XKH-8",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "nanoeX": True, "refrigerant": "R32"},
        "referencePriceVnd": 11990000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh/daikin-fthf35ravmv-vs-panasonic-cu-cs-xu9xkh-8",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-panasonic-pu9wkh8m",
        "brand": "Panasonic",
        "model": "CU/CS-PU9WKH-8M",
        "name": "Máy lạnh Panasonic Inverter 1 HP CU/CS-PU9WKH-8M",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "nanoeG": True, "refrigerant": "R32"},
        "referencePriceVnd": 10690000,
        "manufacturerWarrantyMonths": 12,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-lg-b10end",
        "brand": "LG",
        "model": "B10END",
        "name": "Máy lạnh 2 chiều LG Inverter 1 HP B10END",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.0, "inverter": True, "twoWay": True},
        "referencePriceVnd": 10490000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "ac-samsung-ar13tyhycwknsv",
        "brand": "Samsung",
        "model": "AR13TYHYCWKNSV",
        "name": "Máy lạnh Samsung Inverter 1.5 HP AR13TYHYCWKNSV",
        "deviceCategory": "AC",
        "specs": {"capacityHp": 1.5, "inverter": True, "refrigerant": "R32"},
        "referencePriceVnd": 11290000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- WASHER (Máy giặt) ---
    {
        "key": "washer-electrolux-ewf1023p5sc",
        "brand": "Electrolux",
        "model": "EWF1023P5SC",
        "name": "Máy giặt Electrolux UltimateCare 500 Inverter 10 kg EWF1023P5SC",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 10.0, "inverter": True, "drumType": "FRONT_LOAD"},
        "referencePriceVnd": 11490000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/bang-gia-may-giat-1585484",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-lg-fb1209s5w",
        "brand": "LG",
        "model": "FB1209S5W",
        "name": "Máy giặt LG Inverter 9 kg FB1209S5W",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 9.0, "inverter": True, "drumType": "FRONT_LOAD"},
        "referencePriceVnd": 7990000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/bang-gia-may-giat-1585484",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-lg-f2515sntg",
        "brand": "LG",
        "model": "F2515SNTG",
        "name": "Máy giặt LG Inverter 15 kg F2515SNTG",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 15.0, "inverter": True, "drumType": "FRONT_LOAD"},
        "referencePriceVnd": 15590000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/bang-gia-may-giat-1585484",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-samsung-ww10dg6u34lbsv",
        "brand": "Samsung",
        "model": "WW10DG6U34LBSV",
        "name": "Máy giặt Samsung Inverter 10 kg WW10DG6U34LBSV",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 10.0, "inverter": True, "drumType": "FRONT_LOAD"},
        "referencePriceVnd": 8390000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/bang-gia-may-giat-1585484",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-samsung-wa10t5260bysv",
        "brand": "Samsung",
        "model": "WA10T5260BY/SV",
        "name": "Máy giặt Samsung Inverter 10 kg WA10T5260BY/SV",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 10.0, "inverter": True, "drumType": "TOP_LOAD"},
        "referencePriceVnd": 7490000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/kich-thuoc-cac-dong-may-giat-hien-nay-1090593",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-aqua-aw11bp4657mb",
        "brand": "Aqua",
        "model": "AW11-BP4657M(B)",
        "name": "Máy giặt Aqua Inverter 11 kg AW11-BP4657M(B)",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 11.0, "inverter": True, "drumType": "FRONT_LOAD"},
        "referencePriceVnd": 8990000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/kich-thuoc-cac-dong-may-giat-hien-nay-1090593",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "washer-aqua-awm8316kb",
        "brand": "Aqua",
        "model": "AWM8-316K(B)",
        "name": "Máy giặt Aqua 8 kg AWM8-316K(B)",
        "deviceCategory": "WASHER",
        "specs": {"capacityKg": 8.0, "inverter": False, "drumType": "TOP_LOAD"},
        "referencePriceVnd": 4590000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/bang-gia-may-giat-1585484",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- FRIDGE (Tủ lạnh) ---
    {
        "key": "fridge-samsung-rt20har8dbusv",
        "brand": "Samsung",
        "model": "RT20HAR8DBU/SV",
        "name": "Tủ lạnh Samsung Inverter 208 lít RT20HAR8DBU/SV",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 208, "inverter": True, "doors": 2},
        "referencePriceVnd": 6290000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/top-tu-lanh-ban-chay-nhat-thang-5-2022-dien-may-xanh-1436577",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fridge-toshiba-grrf611wipgv",
        "brand": "Toshiba",
        "model": "GR-RF611WI-PGV(22)-XK",
        "name": "Tủ lạnh Toshiba Inverter 474 lít GR-RF611WI-PGV(22)-XK",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 474, "inverter": True, "doors": 4},
        "referencePriceVnd": 18990000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/tu-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fridge-toshiba-grb22vuukg",
        "brand": "Toshiba",
        "model": "GR-B22VU UKG",
        "name": "Tủ lạnh Toshiba Inverter 180 lít GR-B22VU UKG",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 180, "inverter": True, "doors": 2},
        "referencePriceVnd": 5580000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/tu-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fridge-panasonic-nry590ymmv",
        "brand": "Panasonic",
        "model": "NR-YW590YMMV",
        "name": "Tủ lạnh Panasonic Inverter 540 lít 4 cánh NR-YW590YMMV",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 540, "inverter": True, "doors": 4},
        "referencePriceVnd": 42990000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/chon-mua-tu-lanh-theo-kich-thuoc-1076853",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fridge-panasonic-nrbl267pkv1",
        "brand": "Panasonic",
        "model": "NR-BL267PKV1",
        "name": "Tủ lạnh Panasonic Inverter 234 lít NR-BL267PKV1",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 234, "inverter": True, "doors": 2},
        "referencePriceVnd": 7290000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/tu-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fridge-aqua-aqrt220fafb",
        "brand": "Aqua",
        "model": "AQR-T220FA(FB)",
        "name": "Tủ lạnh Aqua Inverter 189 lít AQR-T220FA(FB)",
        "deviceCategory": "FRIDGE",
        "specs": {"capacityLiters": 189, "inverter": True, "doors": 2},
        "referencePriceVnd": 5390000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/tu-lanh",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- WATER_HEATER (Máy nước nóng) ---
    {
        "key": "wh-ariston-an215rs25fe",
        "brand": "Ariston",
        "model": "AN2 15 RS 2.5 FE",
        "name": "Máy nước nóng gián tiếp Ariston 15 lít 2500W AN2 15 RS 2.5 FE",
        "deviceCategory": "WATER_HEATER",
        "specs": {"capacityLiters": 15, "powerWatts": 2500, "elcb": True, "heatingType": "INDIRECT"},
        "referencePriceVnd": 2890000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-doi-tra/may-nuoc-nong",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "wh-ferroli-divossn",
        "brand": "Ferroli",
        "model": "DIVO SSN",
        "name": "Máy nước nóng trực tiếp Ferroli 4500W DIVO SSN",
        "deviceCategory": "WATER_HEATER",
        "specs": {"powerWatts": 4500, "pump": False, "elcb": True, "heatingType": "DIRECT"},
        "referencePriceVnd": 2050000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/5-may-nuoc-nong-gia-re-hap-dan-761128",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "wh-ferroli-divossp",
        "brand": "Ferroli",
        "model": "DIVO SSP",
        "name": "Máy nước nóng trực tiếp có bơm Ferroli 4500W DIVO SSP",
        "deviceCategory": "WATER_HEATER",
        "specs": {"powerWatts": 4500, "pump": True, "elcb": True, "heatingType": "DIRECT"},
        "referencePriceVnd": 2830000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/5-may-nuoc-nong-gia-re-hap-dan-761128",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "wh-kangaroo-kg79a2",
        "brand": "Kangaroo",
        "model": "KG79A2",
        "name": "Máy nước nóng gián tiếp Kangaroo 22 lít 2500W KG79A2",
        "deviceCategory": "WATER_HEATER",
        "specs": {"capacityLiters": 22, "powerWatts": 2500, "elcb": True, "heatingType": "INDIRECT"},
        "referencePriceVnd": 2590000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 12,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/5-may-nuoc-nong-gia-re-hap-dan-761128",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- WATER_PURIFIER (Máy lọc nước) ---
    {
        "key": "wp-kangaroo-kg10a17",
        "brand": "Kangaroo",
        "model": "KG10A17",
        "name": "Máy lọc nước RO Kangaroo KG10A17",
        "deviceCategory": "WATER_PURIFIER",
        "specs": {"technology": "RO", "stages": 10},
        "referencePriceVnd": 5490000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/top-may-loc-nuoc-gia-tot-va-co-luot-danh-gia-cao-1478754",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "wp-hoaphat-hpn666",
        "brand": "Hòa Phát",
        "model": "HPN666",
        "name": "Máy lọc nước RO Hydrogen Hòa Phát HPN666",
        "deviceCategory": "WATER_PURIFIER",
        "specs": {"technology": "RO_HYDROGEN", "stages": 10},
        "referencePriceVnd": 5990000,
        "manufacturerWarrantyMonths": 36,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/kinh-nghiem-hay/top-may-loc-nuoc-gia-tot-va-co-luot-danh-gia-cao-1478754",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- FAN (Quạt) ---
    {
        "key": "fan-toshiba-flsa10hvn",
        "brand": "Toshiba",
        "model": "F-LSA10(H)VN",
        "name": "Quạt đứng Toshiba 5 cánh F-LSA10(H)VN",
        "deviceCategory": "FAN",
        "specs": {"blades": 5, "powerWatts": 50},
        "referencePriceVnd": 1090000,
        "manufacturerWarrantyMonths": 12,
        "installable": False,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/quat-dieu-hoa",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fan-senko-l1638",
        "brand": "Senko",
        "model": "L1638",
        "name": "Quạt đứng Senko 3 cánh L1638",
        "deviceCategory": "FAN",
        "specs": {"blades": 3, "powerWatts": 47},
        "referencePriceVnd": 485000,
        "manufacturerWarrantyMonths": 12,
        "installable": False,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/quat-dieu-hoa",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "fan-asia-vy616990",
        "brand": "Asia",
        "model": "VY616990",
        "name": "Quạt đứng Asia 5 cánh VY616990",
        "deviceCategory": "FAN",
        "specs": {"blades": 5, "powerWatts": 55},
        "referencePriceVnd": 750000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/quat-dieu-hoa",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- VACUUM (Máy hút bụi) ---
    {
        "key": "vac-bosch-bgc05aaa2",
        "brand": "Bosch",
        "model": "BGC05AAA2",
        "name": "Máy hút bụi dạng hộp Bosch BGC05AAA2",
        "deviceCategory": "VACUUM",
        "specs": {"powerWatts": 700, "filter": "HEPA"},
        "referencePriceVnd": 2061000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-hut-bui",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "vac-bosch-bbs711w",
        "brand": "Bosch",
        "model": "BBS711W",
        "name": "Máy hút bụi không dây Bosch Unlimited 7 BBS711W",
        "deviceCategory": "VACUUM",
        "specs": {"cordless": True, "filter": "HEPA"},
        "referencePriceVnd": 9990000,
        "manufacturerWarrantyMonths": 24,
        "installable": False,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-hut-bui",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    # --- OTHER (Máy sấy quần áo) ---
    {
        "key": "dryer-electrolux-edh803j5wc",
        "brand": "Electrolux",
        "model": "EDH803J5WC",
        "name": "Máy sấy bơm nhiệt Electrolux 8 kg EDH803J5WC",
        "deviceCategory": "OTHER",
        "specs": {"capacityKg": 8.0, "heatPump": True, "inverter": True},
        "referencePriceVnd": 12990000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-say-quan-ao",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "dryer-casper-td72vwd",
        "brand": "Casper",
        "model": "TD-72VWD",
        "name": "Máy sấy thông hơi Casper 7.2 kg TD-72VWD",
        "deviceCategory": "OTHER",
        "specs": {"capacityKg": 7.2, "heatPump": False},
        "referencePriceVnd": 7150000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-say-quan-ao",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
    {
        "key": "dryer-midea-md100a70",
        "brand": "Midea",
        "model": "MD100A70",
        "name": "Máy sấy thông hơi Midea 7 kg MD100A70",
        "deviceCategory": "OTHER",
        "specs": {"capacityKg": 7.0, "heatPump": False},
        "referencePriceVnd": 6900000,
        "manufacturerWarrantyMonths": 24,
        "installable": True,
        "maintenanceCadenceMonths": 6,
        "provenance": {
            "factOrigin": "VERIFIED_PUBLIC_CATALOG",
            "sourceUrl": "https://www.dienmayxanh.com/may-say-quan-ao",
            "collectedAtUtc": COLLECTED_AT,
        },
    },
]


def _expand_synthetic_catalog_models() -> list[dict[str, Any]]:
    """Expand catalog to ~110 models across all 10 categories & 18 brands with explicit SYNTHETIC_DEMO origin."""
    extra_specs: list[tuple[str, str, str, str, int, int, bool, int, dict[str, Any]]] = [
        # (deviceCategory, brand, model_code, vn_name, ref_price, warr_mo, installable, cadence_mo, specs)
        ("AC", "Daikin", "FTKF35XVMV", "Máy lạnh Daikin Inverter 1.5 HP FTKF35XVMV", 12490000, 12, True, 6, {"capacityHp": 1.5, "inverter": True, "refrigerant": "R32"}),
        ("AC", "Daikin", "FTKB50XVMV", "Máy lạnh Daikin Inverter 2 HP FTKB50XVMV", 17490000, 12, True, 6, {"capacityHp": 2.0, "inverter": True, "refrigerant": "R32"}),
        ("AC", "Panasonic", "CU/CS-PU12ZKH-8M", "Máy lạnh Panasonic Inverter 1.5 HP CU/CS-PU12ZKH-8M", 13690000, 12, True, 6, {"capacityHp": 1.5, "inverter": True, "refrigerant": "R32"}),
        ("AC", "Panasonic", "CU/CS-XU18ZKH-8", "Máy lạnh Panasonic Inverter 2 HP CU/CS-XU18ZKH-8", 22990000, 12, True, 6, {"capacityHp": 2.0, "inverter": True, "nanoeX": True}),
        ("AC", "LG", "V10WIN1", "Máy lạnh LG Dual Inverter 1 HP V10WIN1", 8990000, 24, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "LG", "V13WIN1", "Máy lạnh LG Dual Inverter 1.5 HP V13WIN1", 10990000, 24, True, 6, {"capacityHp": 1.5, "inverter": True}),
        ("AC", "Samsung", "AR10CYFAAWKNSV", "Máy lạnh Samsung WindFree Inverter 1 HP AR10CYFAAWKNSV", 9790000, 24, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "Toshiba", "RAS-H10Z1KCVG-V", "Máy lạnh Toshiba Inverter 1 HP RAS-H10Z1KCVG-V", 9490000, 24, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "Casper", "GC-09IS35", "Máy lạnh Casper Inverter 1 HP GC-09IS35", 6990000, 36, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "Mitsubishi Electric", "MSY-JY25VF", "Máy lạnh Mitsubishi Electric Inverter 1 HP MSY-JY25VF", 11490000, 24, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "Sharp", "AH-X10ZEW", "Máy lạnh Sharp J-Tech Inverter 1 HP AH-X10ZEW", 7890000, 12, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("AC", "Aqua", "AQA-RV10QA2", "Máy lạnh Aqua Inverter 1 HP AQA-RV10QA2", 7590000, 24, True, 6, {"capacityHp": 1.0, "inverter": True}),
        ("WASHER", "LG", "FV1410S4W1", "Máy giặt LG AI DD Inverter 10 kg FV1410S4W1", 10990000, 24, True, 6, {"capacityKg": 10.0, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "LG", "T2109VSAB", "Máy giặt LG Smart Inverter 9 kg T2109VSAB", 6290000, 24, True, 6, {"capacityKg": 9.0, "inverter": True, "drumType": "TOP_LOAD"}),
        ("WASHER", "Electrolux", "EWF9024P5WB", "Máy giặt Electrolux Inverter 9 kg EWF9024P5WB", 9490000, 24, True, 6, {"capacityKg": 9.0, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Electrolux", "EWF1142Q7WB", "Máy giặt Electrolux UltimateCare 700 11 kg EWF1142Q7WB", 14990000, 24, True, 6, {"capacityKg": 11.0, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Samsung", "WW90T634DLN/SV", "Máy giặt Samsung AI EcoBubble 9 kg WW90T634DLN/SV", 9290000, 24, True, 6, {"capacityKg": 9.0, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Toshiba", "TW-BK95G4V(WW)", "Máy giặt Toshiba Inverter 8.5 kg TW-BK95G4V(WW)", 7290000, 24, True, 6, {"capacityKg": 8.5, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Panasonic", "NA-V95FC1LVT", "Máy giặt sấy Panasonic Inverter 9.5 kg NA-V95FC1LVT", 13490000, 24, True, 6, {"capacityKg": 9.5, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Sharp", "ES-FK852EV-W", "Máy giặt Sharp Inverter 8.5 kg ES-FK852EV-W", 6890000, 24, True, 6, {"capacityKg": 8.5, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("WASHER", "Casper", "WF-85I140BGB", "Máy giặt Casper Inverter 8.5 kg WF-85I140BGB", 5990000, 24, True, 6, {"capacityKg": 8.5, "inverter": True, "drumType": "FRONT_LOAD"}),
        ("FRIDGE", "Samsung", "RT31CG5424S9/SV", "Tủ lạnh Samsung Inverter 305 lít RT31CG5424S9/SV", 8990000, 24, False, 12, {"capacityLiters": 305, "inverter": True, "doors": 2}),
        ("FRIDGE", "Samsung", "RS64R5301B4/SV", "Tủ lạnh Samsung Side by Side 617 lít RS64R5301B4/SV", 24990000, 24, False, 12, {"capacityLiters": 617, "inverter": True, "doors": 2}),
        ("FRIDGE", "LG", "GV-B262WB", "Tủ lạnh LG Inverter 266 lít GV-B262WB", 7490000, 24, False, 12, {"capacityLiters": 266, "inverter": True, "doors": 2}),
        ("FRIDGE", "LG", "GR-D257MC", "Tủ lạnh LG Side by Side 635 lít GR-D257MC", 27990000, 24, False, 12, {"capacityLiters": 635, "inverter": True, "doors": 2}),
        ("FRIDGE", "Panasonic", "NR-BX421GPKV", "Tủ lạnh Panasonic Inverter 377 lít NR-BX421GPKV", 14990000, 24, False, 12, {"capacityLiters": 377, "inverter": True, "doors": 2}),
        ("FRIDGE", "Sharp", "SJ-X316E-DS", "Tủ lạnh Sharp J-Tech Inverter 287 lít SJ-X316E-DS", 7190000, 12, False, 12, {"capacityLiters": 287, "inverter": True, "doors": 2}),
        ("FRIDGE", "Sharp", "SJ-FX630V-ST", "Tủ lạnh Sharp Inverter 556 lít 4 cánh SJ-FX630V-ST", 16490000, 12, False, 12, {"capacityLiters": 556, "inverter": True, "doors": 4}),
        ("FRIDGE", "Electrolux", "ETB3440K-A", "Tủ lạnh Electrolux NutriFresh Inverter 312 lít ETB3440K-A", 10490000, 24, False, 12, {"capacityLiters": 312, "inverter": True, "doors": 2}),
        ("FRIDGE", "Mitsubishi Electric", "MR-CX46EJ-BRW-V", "Tủ lạnh Mitsubishi Electric Inverter 358 lít 3 cánh MR-CX46EJ-BRW-V", 17490000, 24, False, 12, {"capacityLiters": 358, "inverter": True, "doors": 3}),
        ("WATER_HEATER", "Ariston", "SL2 20 R 2.5 FE", "Máy nước nóng gián tiếp Ariston Slim2 20 lít SL2 20 R 2.5 FE", 3290000, 24, True, 12, {"capacityLiters": 20, "powerWatts": 2500, "elcb": True}),
        ("WATER_HEATER", "Ariston", "AURES PREMIUM+ 4.5P", "Máy nước nóng trực tiếp có bơm Ariston 4500W AURES PREMIUM+ 4.5P", 4190000, 24, True, 12, {"powerWatts": 4500, "pump": True, "elcb": True}),
        ("WATER_HEATER", "Panasonic", "DH-4RP1VW", "Máy nước nóng trực tiếp có bơm Panasonic 4500W DH-4RP1VW", 3590000, 12, True, 12, {"powerWatts": 4500, "pump": True, "elcb": True}),
        ("WATER_HEATER", "Panasonic", "DH-4US1VW", "Máy nước nóng trực tiếp Panasonic 4500W DH-4US1VW", 2490000, 12, True, 12, {"powerWatts": 4500, "pump": False, "elcb": True}),
        ("WATER_HEATER", "Electrolux", "EWE451KB-DWG2", "Máy nước nóng trực tiếp Electrolux 4500W EWE451KB-DWG2", 2990000, 24, True, 12, {"powerWatts": 4500, "elcb": True}),
        ("WATER_HEATER", "Ferroli", "QQ EVO 20L ME", "Máy nước nóng gián tiếp Ferroli 20 lít QQ EVO 20L ME", 2790000, 24, True, 12, {"capacityLiters": 20, "powerWatts": 2500, "elcb": True}),
        ("WATER_PURIFIER", "Karofi", "KAD-D66", "Máy lọc nước RO nóng nguội lạnh Karofi 11 lõi KAD-D66", 8490000, 36, True, 6, {"technology": "RO", "stages": 11}),
        ("WATER_PURIFIER", "Karofi", "E8RO", "Máy lọc nước RO Karofi 8 lõi E8RO", 4690000, 36, True, 6, {"technology": "RO", "stages": 8}),
        ("WATER_PURIFIER", "Kangaroo", "KG10A4VTU", "Máy lọc nước RO nóng lạnh Kangaroo 10 lõi KG10A4VTU", 7290000, 24, True, 6, {"technology": "RO", "stages": 10}),
        ("WATER_PURIFIER", "Sunhouse", "SHA76210KL", "Máy lọc nước RO nóng nguội lạnh Sunhouse 10 lõi SHA76210KL", 6890000, 24, True, 6, {"technology": "RO", "stages": 10}),
        ("WATER_PURIFIER", "Sunhouse", "SHA8868K", "Máy lọc nước RO Sunhouse 7 lõi SHA8868K", 4190000, 24, True, 6, {"technology": "RO", "stages": 7}),
        ("WATER_PURIFIER", "Panasonic", "TK-AS45", "Máy lọc nước điện giải ion kiềm Panasonic TK-AS45", 22990000, 12, True, 6, {"technology": "ION_ALKALINE", "stages": 4}),
        ("WATER_PURIFIER", "Toshiba", "TWP-W1643SV(W)", "Máy lọc nước RO nóng lạnh Toshiba 4 lõi TWP-W1643SV(W)", 7990000, 12, True, 6, {"technology": "RO", "stages": 4}),
        ("WATER_PURIFIER", "AOSmith", "A1", "Máy lọc nước RO để bàn A.O.Smith A1", 8990000, 12, True, 6, {"technology": "RO_SIDE_STREAM", "stages": 5}),
        ("AIR_PURIFIER", "Sharp", "FP-J30E-A", "Máy lọc không khí Sharp Plasmacluster FP-J30E-A", 2390000, 12, False, 6, {"areaM2": 23, "hepa": True, "plasmacluster": True}),
        ("AIR_PURIFIER", "Sharp", "FP-J40E-W", "Máy lọc không khí Sharp Inverter 30m2 FP-J40E-W", 3690000, 12, False, 6, {"areaM2": 30, "hepa": True, "inverter": True}),
        ("AIR_PURIFIER", "LG", "AS65GDWH0", "Máy lọc không khí LG PuriCare 360 Hit AS65GDWH0", 5490000, 12, False, 6, {"areaM2": 60, "hepa": True}),
        ("AIR_PURIFIER", "Philips", "AC0820/10", "Máy lọc không khí Philips Series 800 AC0820/10", 2990000, 24, False, 6, {"areaM2": 49, "hepa": True}),
        ("AIR_PURIFIER", "Philips", "AC1715/20", "Máy lọc không khí Philips Series 1000i AC1715/20", 4990000, 24, False, 6, {"areaM2": 78, "hepa": True, "wifi": True}),
        ("AIR_PURIFIER", "Xiaomi", "AC-M16-SC", "Máy lọc không khí Xiaomi Smart Air Purifier 4 AC-M16-SC", 3890000, 12, False, 6, {"areaM2": 48, "hepa": True, "wifi": True}),
        ("AIR_PURIFIER", "Daikin", "MC40UVM6-7", "Máy lọc không khí Daikin Streamer 31m2 MC40UVM6-7", 4790000, 12, False, 6, {"areaM2": 31, "hepa": True}),
        ("AIR_PURIFIER", "Samsung", "AX34R3020WW/SV", "Máy lọc không khí Samsung 34m2 AX34R3020WW/SV", 3290000, 12, False, 6, {"areaM2": 34, "hepa": True}),
        ("FAN", "Mitsubishi Electric", "LV16-RA-CY-GY", "Quạt đứng Mitsubishi Electric có remote LV16-RA-CY-GY", 1790000, 12, False, 6, {"blades": 3, "remote": True}),
        ("FAN", "Panasonic", "F-409KBE", "Quạt đứng Panasonic có điều khiển từ xa F-409KBE", 2390000, 12, False, 6, {"blades": 3, "remote": True}),
        ("FAN", "Panasonic", "F-60MZ2", "Quạt trần Panasonic 3 cánh F-60MZ2", 1290000, 12, True, 12, {"blades": 3, "ceilingFan": True}),
        ("FAN", "Sunhouse", "SHD7727", "Quạt điều hòa Sunhouse 40 lít SHD7727", 3690000, 12, False, 6, {"tankLiters": 40, "powerWatts": 150}),
        ("FAN", "Kangaroo", "KG50F62", "Quạt điều hòa Kangaroo 33 lít KG50F62", 2990000, 12, False, 6, {"tankLiters": 33, "powerWatts": 100}),
        ("FAN", "Xiaomi", "BPLDS07DM", "Quạt đứng thông minh Xiaomi Smart Standing Fan 2 Pro", 2190000, 12, False, 6, {"blades": 7, "battery": True}),
        ("VACUUM", "Dreame", "L10S-ULTRA", "Robot hút bụi lau nhà Dreame Bot L10s Ultra", 15990000, 12, False, 6, {"robot": True, "autoEmpty": True, "hepa": True}),
        ("VACUUM", "Roborock", "Q-REVO", "Robot hút bụi lau nhà Roborock Q Revo", 16990000, 12, False, 6, {"robot": True, "autoEmpty": True, "hepa": True}),
        ("VACUUM", "Philips", "FC9350/01", "Máy hút bụi dạng hộp Philips PowerPro Compact FC9350/01", 2590000, 24, False, 6, {"powerWatts": 1800, "filter": "EPA10"}),
        ("VACUUM", "Electrolux", "EC41-2DB", "Máy hút bụi không túi Electrolux 2000W EC41-2DB", 2790000, 24, False, 6, {"powerWatts": 2000, "filter": "HEPA"}),
        ("VACUUM", "Samsung", "VC18M2120SB/SV", "Máy hút bụi Samsung 1800W VC18M2120SB/SV", 2190000, 12, False, 6, {"powerWatts": 1800}),
        ("VACUUM", "Xiaomi", "BHR6783EU", "Robot hút bụi Xiaomi Vacuum S10+ BHR6783EU", 7990000, 12, False, 6, {"robot": True, "hepa": True}),
        ("KITCHEN_APPLIANCE", "Bosch", "PPI82560MS", "Bếp từ đôi lắp âm Bosch Serie 8 PPI82560MS", 13990000, 24, True, 12, {"zones": 2, "powerWatts": 3500, "builtIn": True}),
        ("KITCHEN_APPLIANCE", "Bosch", "SMS4ECI14E", "Máy rửa chén độc lập Bosch Serie 4 13 bộ SMS4ECI14E", 16990000, 24, True, 6, {"placeSettings": 13, "inverter": True}),
        ("KITCHEN_APPLIANCE", "Electrolux", "EHI7280BA", "Bếp từ đôi lắp âm Electrolux EHI7280BA", 11490000, 24, True, 12, {"zones": 2, "powerWatts": 3700, "builtIn": True}),
        ("KITCHEN_APPLIANCE", "Electrolux", "ESF5512LOX", "Máy rửa chén độc lập Electrolux 13 bộ ESF5512LOX", 14990000, 24, True, 6, {"placeSettings": 13}),
        ("KITCHEN_APPLIANCE", "Sunhouse", "SHB9101", "Bếp từ đôi lắp âm Sunhouse SHB9101", 4990000, 36, True, 12, {"zones": 2, "powerWatts": 3600, "builtIn": True}),
        ("KITCHEN_APPLIANCE", "Sunhouse", "SHB6626", "Máy hút mùi áp tường Sunhouse SHB6626", 3190000, 24, True, 6, {"suctionM3h": 1100, "builtIn": True}),
        ("KITCHEN_APPLIANCE", "Panasonic", "NN-ST34HMYUE", "Lò vi sóng Panasonic 25 lít NN-ST34HMYUE", 2690000, 12, False, 12, {"capacityLiters": 25, "powerWatts": 800}),
        ("KITCHEN_APPLIANCE", "Sharp", "R-G222VN-S", "Lò vi sóng có nướng Sharp 20 lít R-G222VN-S", 2190000, 12, False, 12, {"capacityLiters": 20, "grill": True}),
        ("KITCHEN_APPLIANCE", "Toshiba", "ER-SM20(W1)VN", "Lò vi sóng Toshiba 20 lít ER-SM20(W1)VN", 1990000, 12, False, 12, {"capacityLiters": 20}),
        ("KITCHEN_APPLIANCE", "Philips", "HD9270/90", "Nồi chiên không dầu Philips 6.2 lít HD9270/90", 3490000, 24, False, 12, {"capacityLiters": 6.2, "powerWatts": 2000}),
        ("OTHER", "LG", "DVHP09B", "Máy sấy bơm nhiệt LG Dual Inverter 9 kg DVHP09B", 16990000, 24, True, 6, {"capacityKg": 9.0, "heatPump": True, "inverter": True}),
        ("OTHER", "Samsung", "DV90TA240AE/SV", "Máy sấy bơm nhiệt Samsung 9 kg DV90TA240AE/SV", 12990000, 24, True, 6, {"capacityKg": 9.0, "heatPump": True}),
        ("OTHER", "Toshiba", "TD-K90MEV(SK)", "Máy sấy ngưng tụ Toshiba 8 kg TD-K90MEV(SK)", 9490000, 24, True, 6, {"capacityKg": 8.0, "condenser": True}),
        ("OTHER", "Aqua", "AQH-H900G.PS", "Máy sấy bơm nhiệt Aqua 9 kg AQH-H900G.PS", 11490000, 24, True, 6, {"capacityKg": 9.0, "heatPump": True}),
    ]
    out: list[dict[str, Any]] = []
    for cat, brand, model, name, price, warr, inst, cadence, specs in extra_specs:
        slug = f"{cat.lower()}-{brand.lower().replace(' ', '')}-{model.lower().replace('/', '').replace(' ', '').replace('(', '').replace(')', '')}"
        out.append(
            {
                "key": slug,
                "brand": brand,
                "model": model,
                "name": name,
                "deviceCategory": cat,
                "specs": specs,
                "referencePriceVnd": price,
                "manufacturerWarrantyMonths": warr,
                "installable": inst,
                "maintenanceCadenceMonths": cadence,
                "provenance": {
                    "factOrigin": "SYNTHETIC_DEMO",
                    "sourceUrl": "https://www.dienmayxanh.com/",
                    "collectedAtUtc": COLLECTED_AT,
                },
            }
        )
    return out


def build_catalog_snapshot() -> dict[str, Any]:
    all_models = [*VERIFIED_PUBLIC_MODELS, *_expand_synthetic_catalog_models()]
    return {
        "schemaVersion": "1.0.0",
        "datasetVersion": DATASET_VERSION,
        "collectedAtUtc": COLLECTED_AT,
        "verifiedCount": len(VERIFIED_PUBLIC_MODELS),
        "syntheticExpandedCount": len(all_models) - len(VERIFIED_PUBLIC_MODELS),
        "models": all_models,
    }


def _category_to_product_cat(dev_cat: str) -> str:
    return "KITCHEN" if dev_cat == "KITCHEN_APPLIANCE" else dev_cat


def build_business_seed(snapshot: dict[str, Any]) -> dict[str, Any]:
    models = snapshot["models"]

    # 16 Service Categories (6 built-in + 10 expanded Vietnamese demo categories)
    service_categories = [
        {"code": "AC_CLEANING_MAINTENANCE", "name": "Vệ sinh & Bảo dưỡng máy lạnh", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "AC_REPAIR_INSTALL", "name": "Sửa chữa & Lắp đặt máy lạnh", "riskLevel": "HIGH", "requiresQualification": True, "defaultWorkmanshipDays": 30},
        {"code": "ELECTRICAL_REPAIR", "name": "Sửa chữa điện dân dụng", "riskLevel": "HIGH", "requiresQualification": True, "defaultWorkmanshipDays": 30},
        {"code": "PLUMBING", "name": "Sửa chữa ống nước & cấp thoát", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "APPLIANCE_REPAIR", "name": "Sửa chữa thiết bị gia dụng", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 30},
        {"code": "WATER_HEATER_GAS", "name": "Máy nước nóng & Thiết bị gas", "riskLevel": "HIGH", "requiresQualification": True, "defaultWorkmanshipDays": 30},
        {"code": "WASHER_CLEANING_REPAIR", "name": "Vệ sinh & Sửa máy giặt", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 30},
        {"code": "FRIDGE_REPAIR_MAINTENANCE", "name": "Bảo dưỡng & Sửa tủ lạnh", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 30},
        {"code": "WATER_PURIFIER_SERVICE", "name": "Thay lõi & Bảo trì máy lọc nước", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "AIR_PURIFIER_MAINTENANCE", "name": "Vệ sinh & Thay màng lọc không khí", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "KITCHEN_APPLIANCE_INSTALL", "name": "Lắp đặt & Sửa bếp từ, máy rửa chén", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 30},
        {"code": "VACUUM_ROBOT_SERVICE", "name": "Bảo dưỡng máy hút bụi & robot lau nhà", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "FAN_CEILING_INSTALL", "name": "Lắp đặt & Sửa quạt trần, quạt điều hòa", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "DRYER_INSTALL_SERVICE", "name": "Lắp đặt & Bảo trì máy sấy quần áo", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 30},
        {"code": "HOME_SAFETY_INSPECTION", "name": "Kiểm tra an toàn điện nước định kỳ", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
        {"code": "EMERGENCY_HOME_REPAIR", "name": "Xử lý sự cố thiết bị khẩn cấp tại nhà", "riskLevel": "LOW", "requiresQualification": False, "defaultWorkmanshipDays": 14},
    ]

    # 9 Fictional Vietnamese Organizations across HCM (79), Ha Noi (01), Da Nang (48)
    organizations = [
        {"key": "orgSgAc", "name": "Điện Lạnh Gia Đình Sài Gòn (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0319001001", "city": "TP. Hồ Chí Minh", "provinceCode": "79", "wardCode": "26734", "phone": "0901001001", "specialty": "AC"},
        {"key": "orgSgMulti", "name": "Kỹ Thuật Gia Dụng Thủ Đức (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0319001002", "city": "TP. Hồ Chí Minh", "provinceCode": "79", "wardCode": "26737", "phone": "0901001002", "specialty": "MULTI"},
        {"key": "orgSgWater", "name": "Chăm Sóc Nước Sạch Nam Bộ (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0319001003", "city": "TP. Hồ Chí Minh", "provinceCode": "79", "wardCode": "26740", "phone": "0901001003", "specialty": "WATER"},
        {"key": "orgSgParts", "name": "Kho Linh Kiện Điện Máy Chợ Lớn (Demo)", "type": "COMMERCE", "legalEntityType": "COMPANY", "taxCode": "0319001004", "city": "TP. Hồ Chí Minh", "provinceCode": "79", "wardCode": "26743", "phone": "0901001004", "specialty": "PARTS"},
        {"key": "orgSgKitchen", "name": "Thiết Bị Bếp & Gia Dụng Phú Nhuận (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0319001005", "city": "TP. Hồ Chí Minh", "provinceCode": "79", "wardCode": "26746", "phone": "0901001005", "specialty": "KITCHEN"},
        {"key": "orgHnAc", "name": "Điện Lạnh Hoàn Kiếm (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0109002001", "city": "Hà Nội", "provinceCode": "01", "wardCode": "00004", "phone": "0902002001", "specialty": "AC"},
        {"key": "orgHnService", "name": "Bảo Trì Gia Dụng Cầu Giấy (Demo)", "type": "SERVICE", "legalEntityType": "COMPANY", "taxCode": "0109002002", "city": "Hà Nội", "provinceCode": "01", "wardCode": "00006", "phone": "0902002002", "specialty": "SERVICE"},
        {"key": "orgDnMulti", "name": "Điện Máy & Dịch Vụ Sông Hàn (Demo)", "type": "BOTH", "legalEntityType": "COMPANY", "taxCode": "0409003001", "city": "Đà Nẵng", "provinceCode": "48", "wardCode": "20194", "phone": "0903003001", "specialty": "MULTI"},
        {"key": "orgDnParts", "name": "Vật Tư Điện Lạnh Miền Trung (Demo)", "type": "COMMERCE", "legalEntityType": "COMPANY", "taxCode": "0409003002", "city": "Đà Nẵng", "provinceCode": "48", "wardCode": "20195", "phone": "0903003002", "specialty": "PARTS"},
    ]

    # Identities: 1 Admin + 9 Owners + 6 Admins/Staff + 28 Technicians + 24 Customers = 68 synthetic identities
    identities: list[dict[str, Any]] = [
        {"key": "demoAdmin", "role": "ADMIN", "fullName": "Quản Trị Viên HomeCare Demo", "email": "demo-admin@homecare.test"},
    ]
    for org in organizations:
        ok = org["key"]
        identities.append(
            {
                "key": f"owner_{ok}",
                "role": "ORGANIZATION",
                "orgKey": ok,
                "orgRole": "ORG_OWNER",
                "fullName": f"Chủ Đơn Vị {org['name']}",
                "email": f"demo-owner-{ok.lower()}@homecare.test",
            }
        )
    # Add ORG_ADMIN and ORG_STAFF to key orgs (ORG_ADMIN used to verify 403 on manual refund confirm!)
    for ok in ("orgSgAc", "orgSgMulti", "orgSgWater"):
        identities.append(
            {
                "key": f"orgAdmin_{ok}",
                "role": "ORGANIZATION",
                "orgKey": ok,
                "orgRole": "ORG_ADMIN",
                "fullName": f"Quản Lý Vận Hành {ok}",
                "email": f"demo-orgadmin-{ok.lower()}@homecare.test",
            }
        )
        identities.append(
            {
                "key": f"staff_{ok}",
                "role": "ORGANIZATION",
                "orgKey": ok,
                "orgRole": "ORG_STAFF",
                "fullName": f"Điều Phối Viên {ok}",
                "email": f"demo-staff-{ok.lower()}@homecare.test",
            }
        )

    tech_names = [
        "Trần Minh Hoàng", "Nguyễn Quốc Bảo", "Lê Văn Dũng", "Phạm Thanh Tùng",
        "Võ Hữu Phước", "Đặng Văn Khoa", "Bùi Quang Huy", "Đỗ Minh Tuấn",
        "Huỳnh Tấn Phát", "Phan Văn Lộc", "Ngô Đức Thành", "Trương Văn Nam",
        "Lý Hoàng Long", "Vũ Tiến Đạt", "Dương Công Danh", "Hoàng Anh Quân",
        "Nguyễn Trung Hiếu", "Trần Gia Hưng", "Lê Nhật Minh", "Phạm Quốc Khánh",
        "Võ Thành Công", "Đặng Minh Trí", "Bùi Văn Sơn", "Đỗ Hoàng Phúc",
        "Huỳnh Văn Tâm", "Phan Đình Trọng", "Ngô Minh Khang", "Trương Quốc Việt",
    ]
    service_orgs = [o for o in organizations if o["type"] in ("SERVICE", "BOTH")]
    skill_sets = [
        ["AC_CLEANING_MAINTENANCE", "WASHER_CLEANING_REPAIR", "FRIDGE_REPAIR_MAINTENANCE"],
        ["AC_CLEANING_MAINTENANCE", "WATER_PURIFIER_SERVICE", "AIR_PURIFIER_MAINTENANCE"],
        ["APPLIANCE_REPAIR", "KITCHEN_APPLIANCE_INSTALL", "VACUUM_ROBOT_SERVICE"],
        ["PLUMBING", "FAN_CEILING_INSTALL", "DRYER_INSTALL_SERVICE", "HOME_SAFETY_INSPECTION"],
    ]
    for i, tname in enumerate(tech_names):
        org = service_orgs[i % len(service_orgs)]
        identities.append(
            {
                "key": f"tech_{i+1:02d}",
                "role": "TECHNICIAN",
                "orgKey": org["key"],
                "orgRole": "ORG_TECHNICIAN",
                "fullName": tname,
                "skills": skill_sets[i % len(skill_sets)],
                "email": f"demo-tech-{i+1:02d}@homecare.test",
            }
        )

    customer_names = [
        "Nguyễn Minh Anh", "Trần Thị Thu Hà", "Lê Hoàng Nam", "Phạm Ngọc Mai",
        "Võ Thị Kim Liên", "Đặng Quốc Cường", "Bùi Thị Lan Anh", "Đỗ Văn Hùng",
        "Huỳnh Ngọc Trâm", "Phan Minh Quân", "Ngô Thị Thanh Thảo", "Trương Văn Hải",
        "Lý Thị Mỹ Duyên", "Vũ Hoàng Sơn", "Dương Thị Khánh Vy", "Hoàng Minh Đức",
        "Nguyễn Thị Bích Ngọc", "Trần Quang Vinh", "Lê Thị Hồng Nhung", "Phạm Văn Kiên",
        "Võ Minh Triết", "Đặng Thị Phương Thảo", "Bùi Quốc Thịnh", "Đỗ Thị Ngọc Hân",
    ]
    for i, cname in enumerate(customer_names):
        identities.append(
            {
                "key": f"cust_{i+1:02d}",
                "role": "CUSTOMER",
                "fullName": cname,
                "email": f"demo-customer-{i+1:02d}@homecare.test",
            }
        )

    # 48 Service Offerings across the 7 service-enabled organizations (all LOW risk so publish succeeds without external doc upload)
    offering_templates = [
        ("AC_CLEANING_MAINTENANCE", "Vệ sinh & bảo dưỡng máy lạnh treo tường", "FIXED", 220000, 90),
        ("AC_CLEANING_MAINTENANCE", "Vệ sinh máy lạnh âm trần / tủ đứng", "FIXED", 450000, 120),
        ("WASHER_CLEANING_REPAIR", "Vệ sinh lồng giặt máy giặt cửa ngang", "FIXED", 380000, 90),
        ("WASHER_CLEANING_REPAIR", "Kiểm tra & sửa chữa lỗi máy giặt tại nhà", "QUOTE_REQUIRED", 120000, 60),
        ("FRIDGE_REPAIR_MAINTENANCE", "Bảo dưỡng & kiểm tra gas tủ lạnh Inverter", "QUOTE_REQUIRED", 150000, 60),
        ("WATER_PURIFIER_SERVICE", "Thay bộ lõi lọc thô 1-2-3 máy lọc nước RO", "FIXED", 180000, 45),
        ("AIR_PURIFIER_MAINTENANCE", "Vệ sinh cảm biến & thay màng lọc không khí", "FIXED", 150000, 45),
        ("KITCHEN_APPLIANCE_INSTALL", "Lắp đặt bếp từ đôi âm / máy rửa chén", "FIXED", 350000, 90),
        ("VACUUM_ROBOT_SERVICE", "Bảo dưỡng & vệ sinh robot hút bụi lau nhà", "FIXED", 250000, 60),
        ("FAN_CEILING_INSTALL", "Lắp đặt & cân chỉnh quạt trần dân dụng", "FIXED", 280000, 60),
        ("DRYER_INSTALL_SERVICE", "Lắp đặt & vệ sinh dàn ngưng máy sấy quần áo", "FIXED", 320000, 90),
        ("PLUMBING", "Kiểm tra rò rỉ & thay van cấp nước thiết bị", "QUOTE_REQUIRED", 100000, 60),
        ("APPLIANCE_REPAIR", "Chẩn đoán & sửa thiết bị gia dụng tại nhà", "QUOTE_REQUIRED", 120000, 60),
        ("HOME_SAFETY_INSPECTION", "Kiểm tra tiếp địa & an toàn ổ cắm thiết bị", "FIXED", 190000, 60),
    ]
    service_offerings: list[dict[str, Any]] = []
    for idx in range(48):
        org = service_orgs[idx % len(service_orgs)]
        cat, title, ptype, base_price, dur = offering_templates[idx % len(offering_templates)]
        service_offerings.append(
            {
                "key": f"off_{idx+1:02d}",
                "orgKey": org["key"],
                "name": f"{title} — {org['city']}",
                "category": cat,
                "priceType": ptype,
                "basePrice": base_price + (idx % 3) * 20000,
                "inspectionFee": 100000 if ptype == "QUOTE_REQUIRED" else 0,
                "durationMinutes": dur,
            }
        )

    # Products: 72 LARGE_APPLIANCE products mapped to catalog models + 88 parts/supplies/tools = 160 products
    commerce_orgs = [o for o in organizations if o["type"] in ("COMMERCE", "BOTH")]
    products: list[dict[str, Any]] = []
    for idx, m in enumerate(models[:72]):
        org = commerce_orgs[idx % len(commerce_orgs)]
        # Synthetic shop selling price slightly varied from reference price (clearly distinct from manufacturer fact)
        sell_price = int(round(m["referencePriceVnd"] * (0.96 + (idx % 5) * 0.015) / 10000) * 10000)
        products.append(
            {
                "key": f"prod_app_{idx+1:03d}",
                "orgKey": org["key"],
                "catalogModelKey": m["key"],
                "sku": f"DEMO-APP-{idx+1:03d}",
                "name": m["name"],
                "category": _category_to_product_cat(m["deviceCategory"]),
                "brand": m["brand"],
                "model": m["model"],
                "productType": "LARGE_APPLIANCE",
                "unitPrice": sell_price,
                "warrantyMonths": m["manufacturerWarrantyMonths"],
                "returnWindowDays": 7,
                "deviceEligibility": "REQUIRED",
                "warrantyStartTrigger": "DELIVERY_DATE",
                "installable": bool(m["installable"]),
                "initialStock": 8 + (idx % 12),
                "compatibilityStatus": "UNKNOWN",
                "mediaPurpose": "PUBLIC_IMAGE",
            }
        )

    part_templates = [
        ("AC", "SMALL_PART", "Lưới lọc bụi kháng khuẩn PM2.5 máy lạnh", "Daikin", 185000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("AC", "MAJOR_PART", "Tụ khởi động máy nén 35uF chính hãng", "Panasonic", 240000, 6, 7, "OPTIONAL", "UNKNOWN"),
        ("AC", "SUPPLY", "Chai xịt vệ sinh dàn lạnh bọt tuyết 500ml", "3M Home", 95000, 0, 7, "NONE", "UNKNOWN"),
        ("AC", "MAJOR_PART", "Remote điều khiển máy lạnh đa năng Inverter", "LG", 165000, 6, 7, "OPTIONAL", "UNKNOWN"),
        ("AC", "TOOL", "Áo trùm vệ sinh máy lạnh vải chống thấm", "HomeCare Tools", 215000, 0, 15, "NONE", "UNKNOWN"),
        ("WASHER", "SMALL_PART", "Ống cấp nước máy giặt chống xoắn 2m", "LG", 130000, 0, 15, "OPTIONAL", "UNKNOWN"),
        ("WASHER", "MAJOR_PART", "Van cấp nước điện từ máy giặt cửa ngang", "Electrolux", 320000, 6, 7, "OPTIONAL", "UNKNOWN"),
        ("WASHER", "SUPPLY", "Hộp 12 viên tẩy vệ sinh lồng giặt sinh học", "HomeCare Clean", 85000, 0, 7, "NONE", "UNKNOWN"),
        ("WASHER", "MAJOR_PART", "Bơm xả nước máy giặt cửa ngang", "Samsung", 410000, 12, 7, "OPTIONAL", "UNKNOWN"),
        ("FRIDGE", "MAJOR_PART", "Ron cao su cửa tủ lạnh kháng khuẩn", "Toshiba", 295000, 6, 15, "OPTIONAL", "UNKNOWN"),
        ("FRIDGE", "SMALL_PART", "Bộ lọc than hoạt tính khử mùi tủ lạnh", "Samsung", 160000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("FRIDGE", "MAJOR_PART", "Quạt dàn lạnh tủ lạnh Inverter 12V", "Panasonic", 360000, 6, 7, "OPTIONAL", "UNKNOWN"),
        ("WATER_PURIFIER", "SUPPLY", "Bộ 3 lõi lọc thô PP-UDF-CTO 10 inch", "Karofi", 220000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("WATER_PURIFIER", "MAJOR_PART", "Màng lọc RO 100GPD lõi thay thế", "Kangaroo", 490000, 12, 15, "OPTIONAL", "UNKNOWN"),
        ("WATER_PURIFIER", "SMALL_PART", "Van áp thấp / áp cao máy lọc nước RO", "Karofi", 110000, 3, 7, "OPTIONAL", "UNKNOWN"),
        ("WATER_HEATER", "MAJOR_PART", "Ổ cắm chống giật ELCB 20A cho bình nóng lạnh", "Ariston", 330000, 12, 15, "NONE", "UNKNOWN"),
        ("WATER_HEATER", "SMALL_PART", "Thanh Magie chống ăn mòn bình nước nóng", "Ferroli", 155000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("AIR_PURIFIER", "SUPPLY", "Màng lọc HEPA H13 thay thế máy lọc không khí", "Sharp", 450000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("AIR_PURIFIER", "SUPPLY", "Màng lọc than hoạt tính khử mùi phòng ngủ", "Philips", 340000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("VACUUM", "SUPPLY", "Bộ chổi cạnh & khăn lau robot hút bụi", "Dreame", 210000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("VACUUM", "SUPPLY", "Bộ lọc HEPA thay thế máy hút bụi", "Bosch", 260000, 0, 7, "OPTIONAL", "UNKNOWN"),
        ("KITCHEN", "SUPPLY", "Muối & viên rửa chén chuyên dụng 30 viên", "Bosch", 280000, 0, 7, "NONE", "UNKNOWN"),
    ]
    for i in range(88):
        cat, ptype, name, brand, price, warr, ret_days, elig, compat = part_templates[i % len(part_templates)]
        variant = (i // len(part_templates)) + 1
        org = commerce_orgs[i % len(commerce_orgs)]
        products.append(
            {
                "key": f"prod_part_{i+1:03d}",
                "orgKey": org["key"],
                "sku": f"DEMO-PRT-{i+1:03d}",
                "name": f"{name} (Gói #{variant})",
                "category": cat,
                "brand": brand,
                "model": f"PRT-{cat}-{variant:02d}",
                "productType": ptype,
                "unitPrice": price + (variant - 1) * 15000,
                "warrantyMonths": warr,
                "returnWindowDays": ret_days,
                "deviceEligibility": elig,
                "warrantyStartTrigger": "DELIVERY_DATE",
                "installable": False,
                "initialStock": 25 + (i % 40),
                "compatibilityStatus": compat,
                "mediaPurpose": "PUBLIC_IMAGE",
            }
        )

    # 24 Households with 72 Appliances (3 devices per household across all 10 categories)
    households: list[dict[str, Any]] = []
    streets = [
        ("123 Lê Lợi, Quận 1, TP. HCM", "79", "26734"),
        ("45 Nguyễn Huệ, Quận 1, TP. HCM", "79", "26734"),
        ("88 Võ Văn Ngân, TP. Thủ Đức, TP. HCM", "79", "26737"),
        ("210 Phan Xích Long, Phú Nhuận, TP. HCM", "79", "26746"),
        ("18 Tràng Tiền, Hoàn Kiếm, Hà Nội", "01", "00004"),
        ("62 Xuân Thủy, Cầu Giấy, Hà Nội", "01", "00006"),
        ("74 Bạch Đằng, Hải Châu, Đà Nẵng", "48", "20194"),
        ("15 Võ Nguyên Giáp, Sơn Trà, Đà Nẵng", "48", "20195"),
    ]
    for i in range(24):
        cust_key = f"cust_{i+1:02d}"
        addr_line, prov_code, ward_code = streets[i % len(streets)]
        hh_devices: list[dict[str, Any]] = []
        for slot in range(3):
            m = models[(i * 3 + slot) % len(models)]
            hh_devices.append(
                {
                    "key": f"dev_{i+1:02d}_{slot+1}",
                    "catalogModelKey": m["key"],
                    "name": f"{m['name']} (Phòng {slot+1})",
                    "deviceType": m["deviceCategory"],
                    "brand": m["brand"],
                    "model": m["model"],
                    "serial": f"DEMO-SN-{i+1:02d}-{slot+1:02d}",
                }
            )
        households.append(
            {
                "key": f"hh_{i+1:02d}",
                "ownerKey": cust_key,
                "name": f"Nhà riêng {customer_names[i]}",
                "address": {"line": addr_line, "provinceCode": prov_code, "wardCode": ward_code},
                "devices": hh_devices,
            }
        )

    return {
        "schemaVersion": "1.0.0",
        "datasetVersion": DATASET_VERSION,
        "dataset": "HOMECARE_REALISTIC_DEMO",
        "syntheticOnly": True,
        "isolatedFromE2E": True,
        "relativeDates": True,
        "serviceCategories": service_categories,
        "organizations": organizations,
        "identities": identities,
        "serviceOfferings": service_offerings,
        "products": products,
        "households": households,
    }


def _make_png(width: int, height: int, rgb_top: tuple[int, int, int], rgb_bot: tuple[int, int, int]) -> bytes:
    """Pure-Python clean gradient PNG illustration (no external dependencies, no hotlinking)."""
    raw_rows = bytearray()
    for y in range(height):
        raw_rows.append(0)  # filter byte
        t = y / max(1, height - 1)
        r = int(rgb_top[0] * (1 - t) + rgb_bot[0] * t)
        g = int(rgb_top[1] * (1 - t) + rgb_bot[1] * t)
        b = int(rgb_top[2] * (1 - t) + rgb_bot[2] * t)
        # Subtle clean border frame
        if y < 6 or y >= height - 6:
            row = bytes([15, 122, 58]) * width
        else:
            row = bytes([15, 122, 58]) * 6 + bytes([r, g, b]) * (width - 12) + bytes([15, 122, 58]) * 6
        raw_rows.extend(row)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(bytes(raw_rows), 9))
        + chunk(b"IEND", b"")
    )


def generate_category_media(media_dir: Path) -> int:
    """Generate clean local PNG category illustrations for Media Service upload."""
    media_dir.mkdir(parents=True, exist_ok=True)
    palettes: dict[str, tuple[tuple[int, int, int], tuple[int, int, int]]] = {
        "AC": ((220, 245, 232), (185, 230, 208)),
        "WASHER": ((222, 238, 250), (190, 218, 242)),
        "FRIDGE": ((230, 242, 245), (200, 224, 232)),
        "WATER_HEATER": ((252, 235, 222), (244, 210, 186)),
        "WATER_PURIFIER": ((218, 244, 248), (182, 228, 236)),
        "AIR_PURIFIER": ((232, 246, 238), (204, 234, 216)),
        "FAN": ((236, 244, 230), (210, 228, 200)),
        "VACUUM": ((238, 236, 248), (214, 210, 236)),
        "KITCHEN": ((250, 240, 224), (238, 220, 192)),
        "ELECTRICAL": ((252, 244, 216), (242, 226, 178)),
        "OTHER": ((236, 240, 238), (214, 222, 218)),
    }
    for cat, (top, bot) in palettes.items():
        (media_dir / f"demo-{cat.lower()}.png").write_bytes(_make_png(160, 120, top, bot))
    return len(palettes)


def main() -> int:
    demo_dir = Path(__file__).resolve().parent.parent / "fixtures" / "demo"
    demo_dir.mkdir(parents=True, exist_ok=True)

    snapshot = build_catalog_snapshot()
    (demo_dir / "catalog-snapshot.json").write_text(
        json.dumps(snapshot, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    biz = build_business_seed(snapshot)
    (demo_dir / "demo-business-seed.json").write_text(
        json.dumps(biz, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    img_count = generate_category_media(demo_dir / "media")
    print(
        f"BUILT DEMO FIXTURES: models={len(snapshot['models'])} "
        f"(verified={snapshot['verifiedCount']}, synthetic={snapshot['syntheticExpandedCount']}), "
        f"orgs={len(biz['organizations'])}, identities={len(biz['identities'])}, "
        f"products={len(biz['products'])}, offerings={len(biz['serviceOfferings'])}, "
        f"households={len(biz['households'])}, categoryPngs={img_count}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
