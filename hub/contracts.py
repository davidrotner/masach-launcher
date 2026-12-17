from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

from .config import DEFAULT_CONTRACTS_DIR


class ContractError(ValueError):
    pass


class Contracts:
    """Loads frozen v1 constants and JSON Schemas for strict request checks."""

    def __init__(self, contracts_dir: Path = DEFAULT_CONTRACTS_DIR) -> None:
        self.dir = Path(contracts_dir)
        self.constants = json.loads((self.dir / "policies" / "constants.json").read_text(encoding="utf-8"))
        self.schema_roots: dict[str, dict[str, Any]] = {}
        self.registry = Registry()
        for p in sorted((self.dir / "schemas").glob("*.schema.json")):
            root = json.loads(p.read_text(encoding="utf-8"))
            self.schema_roots[p.name] = root
            resource = Resource.from_contents(root, default_specification=DRAFT202012)
            self.registry = self.registry.with_resource(root["$id"], resource)
            self.registry = self.registry.with_resource(p.resolve().as_uri(), resource)
        self.format_checker = FormatChecker()

    def validator(self, ref: str) -> Draft202012Validator:
        file_part, _, frag = ref.partition("#")
        name = Path(file_part).name
        root = self.schema_roots.get(name)
        if root is None:
            raise ContractError(f"unknown schema {name}")
        if frag:
            schema = {
                "$schema": "https://json-schema.org/draft/2020-12/schema",
                "$id": root["$id"],
                "$defs": root.get("$defs", {}),
                "$ref": "#" + frag,
            }
        else:
            schema = root
        return Draft202012Validator(schema, registry=self.registry, format_checker=self.format_checker)

    def errors(self, ref: str, instance: Any) -> list[str]:
        try:
            return [e.message[:300] for e in self.validator(ref).iter_errors(instance)]
        except Exception as exc:  # malformed instance traversal etc.
            return [f"validation_error:{type(exc).__name__}"]

    def valid(self, ref: str, instance: Any) -> bool:
        return not self.errors(ref, instance)
