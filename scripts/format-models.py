"""Format the catalog with one record per model."""

import json
from pathlib import Path


def compact(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def provider_fields(provider):
    for key, value in provider.items():
        if key == "models":
            models = ",\n".join(
                f"      {compact(name)}:{compact(model)}" for name, model in value.items()
            )
            yield f'    "models":{{\n{models}\n    }}'
        else:
            yield f"    {compact(key)}:{compact(value)}"


def main():
    path = Path("resources/models.dev.json")
    downloaded = path.with_suffix(".json.tmp")
    catalog = json.loads(downloaded.read_text(encoding="utf-8"), object_pairs_hook=lambda pairs: dict(sorted(pairs)))
    providers = []
    for key, provider in catalog.items():
        fields = ",\n".join(provider_fields(provider))
        providers.append(f"  {compact(key)}:{{\n{fields}\n  }}")
    downloaded.write_text("{\n" + ",\n".join(providers) + "\n}\n", encoding="utf-8")
    downloaded.replace(path)


if __name__ == "__main__":
    main()
