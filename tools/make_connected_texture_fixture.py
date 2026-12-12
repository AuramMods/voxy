#!/usr/bin/env python3
"""Write the Forge 1.20.1 connected-texture QA datapack."""

import argparse
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


BLOCKS = (
    ("create_glass", "create:framed_glass"),
    ("create_casing", "create:andesite_casing"),
    ("hexerei_wood", "hexerei:polished_mahogany_connected"),
    ("thaumaturge_stone", "thaumaturge:stone_arcane"),
    ("thaumaturge_glass", "thaumaturge:warded_glass"),
)

TINKERS_BLOCKS = (
    ("clear_glass", "tconstruct:clear_glass"),
    ("seared_glass", "tconstruct:seared_glass"),
    ("scorched_glass", "tconstruct:scorched_glass"),
    ("stained_glass", "tconstruct:blue_clear_stained_glass"),
    ("clear_glass_pane", "tconstruct:clear_glass_pane"),
)

# X and Y offsets from (0, 160) at negative and positive voxel coordinates.
# Include a solid patch, a missing diagonal, a concave edge, and an isolated block.
PANEL = (
    "#.#......",
    "..###.#..",
    "..#####..",
    "..#####..",
    "....####.",
    ".....###.",
)


def build_functions(blocks):
    setup = [
        "fill -12 154 -20 27 167 20 minecraft:air",
        "fill -12 155 -20 27 155 20 minecraft:smooth_stone",
    ]
    functions = {}
    for index, (name, block) in enumerate(blocks):
        z = -13 + 6 * index
        for row, pattern in enumerate(PANEL):
            y = 163 - row
            for column, tile in enumerate(pattern):
                if tile == "#":
                    setup.append(f"setblock {column - 4} {y} {z} {block}")
        # Return one edge around the corner so we can compare adjacent faces.
        setup.append(f"fill 2 158 {z + 1} 2 159 {z + 2} {block}")
        # Each floor panel crosses Z=0, and the first panel crosses X=0 as well.
        x = -2 + index * 5
        setup.append(f"fill {x} 159 -2 {x + 3} 159 2 {block}")
        setup.append(f"setblock {x + 2} 159 0 minecraft:air")
        setup.append(f"setblock {x + 3} 160 1 {block}")
        functions[f"view/{name}"] = [
            f"tp @s -0.5 161 {z - 4.0} facing 0 160 {z}",
        ]
        functions[f"edit/{name}_add"] = [f"setblock 0 160 {z} {block}"]
        functions[f"edit/{name}_remove"] = [f"setblock 0 160 {z} minecraft:air"]
    setup.append('tellraw @a {"text":"Voxy connected-texture fixture initialized"}')
    functions["setup"] = setup
    functions["view/near"] = ["tp @s -10.5 171 -20.5 facing 0 159 0"]
    functions["view/distant"] = ["tp @s -10.5 190 -104.5 facing 0 159 0"]
    functions["view/coarse"] = ["tp @s -10.5 207 -248.5 facing 0 159 0"]
    return functions


def write_fixture(destination, blocks):
    def write(archive, name, content):
        archive.writestr(ZipInfo(name), content, compress_type=ZIP_DEFLATED)

    with ZipFile(destination, "x") as archive:
        metadata = {"pack": {"pack_format": 15, "description": "Voxy LOD0 connected-texture fixture"}}
        write(archive, "pack.mcmeta", json.dumps(metadata, indent=2) + "\n")
        for name, commands in build_functions(blocks).items():
            write(archive, f"data/voxy_ctm_qa/functions/{name}.mcfunction", "\n".join(commands) + "\n")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("destination", type=Path, help="New output .zip file")
    cli.add_argument("--tinkers", action="store_true", help="Use Tinkers' Construct glass and panes")
    args = cli.parse_args()
    write_fixture(args.destination, TINKERS_BLOCKS if args.tinkers else BLOCKS)
