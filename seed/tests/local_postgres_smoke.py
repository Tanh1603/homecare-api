"""Load provisioner outputs into disposable PostgreSQL baseline tables, without a TCP server."""
import json
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

from test_seed_scripts import API_ROOT, FakeGatewayClient, SeedIdempotencyAndRecoveryTest, provision_demo


def smoke_sql():
    fake = FakeGatewayClient()
    config = SeedIdempotencyAndRecoveryTest()._test_cfg()
    seed = API_ROOT / "seed"
    manifest = provision_demo(seed / "fixtures/demo-business-seed.json", seed / "media", config, client=fake)
    yield "BEGIN;"
    for domain in ("commerce", "provider", "household"):
        migrations = API_ROOT / f"services/{domain}-service/src/main/resources/db/migration"
        baseline, = migrations.glob(f"V*__baseline_{domain}_tables.sql")
        yield baseline.read_text("utf-8")

    def rows(name, data):
        # Only synthetic fixture payloads. Convert fake IDs consistently across domains.
        raw = json.dumps(data, ensure_ascii=False).replace("'", "''")
        return f"CREATE TEMP TABLE {name} AS SELECT value AS j FROM jsonb_array_elements('{raw}'::jsonb);"

    yield rows("org", fake.orgs)
    for name in ("products", "offerings", "households", "devices", "techs"):
        yield rows("src_" + name, [x for group in getattr(fake, name).values() for x in group])

    yield """
    INSERT INTO organizations(id,name,type,phone,city,owner_user_id,created_at,updated_at)
    SELECT md5(j->>'id')::uuid,j->>'name',j->>'type',j->>'phone',j->>'city',j->>'id',now(),now() FROM org;
    INSERT INTO providers(id,organization_id,name,city,phone,status,created_at)
    SELECT id,id,name,city,phone,'ACTIVE',now() FROM organizations WHERE type <> 'COMMERCE';
    INSERT INTO merchants(id,organization_id,name,city,status,created_at,owner_profile_id)
    SELECT id,id,name,city,'ACTIVE',now(),owner_user_id FROM organizations WHERE type <> 'SERVICE';
    INSERT INTO service_offerings(id,provider_id,name,category,base_price,price_type,inspection_fee,
        inspection_fee_policy,estimated_duration_minutes,publication_status,active,created_at,thumbnail_url)
    SELECT md5(j->>'id')::uuid,md5(j->>'providerId')::uuid,j->>'name',j->>'category',
        (j->>'basePrice')::bigint,j->>'priceType',(j->>'inspectionFee')::bigint,j->>'inspectionFeePolicy',
        (j->>'estimatedDurationMinutes')::int,j->>'publicationStatus',(j->>'active')::boolean,now(),j->>'thumbnailUrl'
        FROM src_offerings;
    INSERT INTO technicians(id,provider_id,profile_id,full_name,specialties,experience_years,status,created_at)
    SELECT md5(j->>'id')::uuid,md5(j->>'providerId')::uuid,j->>'profileId',j->>'fullName',
        j->>'specialties',(j->>'experienceYears')::int,j->>'status',now() FROM src_techs;
    INSERT INTO products(id,merchant_id,sku,name,category,brand,model,product_type,unit_price,status,
        installable,default_install_category,image_url,created_at)
    SELECT md5(j->>'id')::uuid,md5(j->>'merchantId')::uuid,j->>'sku',j->>'name',j->>'category',
        j->>'brand',j->>'model',j->>'productType',(j->>'unitPrice')::bigint,j->>'status',
        (j->>'installable')::boolean,j->>'defaultInstallCategory',j->>'imageUrl',now() FROM src_products;
    INSERT INTO inventories(id,product_id,available_qty,reserved_qty,updated_at)
    SELECT gen_random_uuid(),md5(j->>'id')::uuid,(j->>'availableQty')::int,0,now() FROM src_products;
    INSERT INTO households(id,owner_profile_id,name,address,timezone,created_at,updated_at)
    SELECT md5(j->>'id')::uuid,j->>'id',j->>'name',j->>'address',j->>'timezone',now(),now() FROM src_households;
    INSERT INTO devices(id,household_id,owner_profile_id,name,device_type,brand,model,serial_number,status,created_at,updated_at)
    SELECT md5(j->>'id')::uuid,md5(j->>'householdId')::uuid,j->>'householdId',j->>'name',j->>'deviceType',
        j->>'brand',j->>'model',j->>'serialNumber','ACTIVE',now(),now() FROM src_devices;
    COMMIT;
    """
    counts = manifest["persistedCounts"]
    for table, key in [("products","products"), ("inventories","products"), ("devices","devices"),
                       ("households","households"), ("technicians","technicians"),
                       ("service_offerings","serviceOfferings"), ("organizations","organizations")]:
        yield f"SELECT 1 / ((count(*) = {int(counts[key])})::int) AS {table}_ok FROM {table};"
    yield """
    SELECT 1 / (NOT EXISTS (
        SELECT FROM service_offerings s LEFT JOIN providers a ON a.id=s.provider_id
        WHERE a.id IS NULL OR ((inspection_fee > 0) = (inspection_fee_policy='NO_FEE'))
        OR NOT EXISTS (SELECT FROM technicians t WHERE t.provider_id=s.provider_id AND t.specialties::jsonb ? s.category)
        UNION ALL SELECT FROM products p LEFT JOIN merchants m ON m.id=p.merchant_id
        LEFT JOIN inventories i ON i.product_id=p.id WHERE m.id IS NULL OR i.available_qty IS NULL OR i.available_qty<0
        OR (p.installable AND NOT EXISTS (SELECT FROM service_offerings s WHERE s.provider_id=p.merchant_id
            AND s.category=p.default_install_category AND s.price_type='FIXED' AND s.active))
        UNION ALL SELECT FROM devices d LEFT JOIN households h ON d.household_id=h.id WHERE h.id IS NULL
    ))::int AS relationships_ok;
    """


if __name__ == "__main__":
    # No existing cluster, host, connection string or user-supplied destination is accepted.
    initdb = shutil.which("initdb")
    postgres = shutil.which("postgres")
    if not initdb or not postgres:
        raise SystemExit("Add PostgreSQL server bin to PATH (initdb and postgres required)")
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("PG")}
    with tempfile.TemporaryDirectory() as tmp:
        db = Path(tmp) / "data"
        subprocess.run([initdb, "-D", db, "--no-locale", "-E", "UTF8", "-A", "trust"],
                       check=True, stdout=subprocess.DEVNULL, env=env)
        result = subprocess.run([postgres, "--single", "-D", db, "-j", "-c", "jit=off",
                                 "-c", "exit_on_error=on", "postgres"],
                                input="\n\n".join(smoke_sql()) + "\n\n", encoding="utf-8",
                                capture_output=True, env=env)
        if result.returncode or "relationships_ok = \"1\"" not in result.stdout:
            raise SystemExit("PostgreSQL smoke failed: " + result.stderr[:500])
        print("Local PostgreSQL baseline projection: PASS")
