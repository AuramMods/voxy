# Voxy LOD0 connected-texture fixture

Use a disposable Forge 1.20.1 creative world with Create 6.0.8, Hexerei 0.4.2.3,
and Thaumaturge 1.1.17. Run the generator from the repository root and put the
result in the test world's `datapacks` directory.

```sh
python3 tools/make_connected_texture_fixture.py /tmp/voxy_ctm_qa.zip
```

For the Mantle fixture, use Tinkers' Construct 3.11.2.166 and Mantle 1.11.97
and pass `--tinkers`. This places clear, seared, scorched and blue stained
glass, plus clear glass panes. Check that the clear tiles have no seams in
the interior and that stained glass keeps its translucent tint. The edit
functions use the panel names `clear_glass`, `seared_glass`, `scorched_glass`,
`stained_glass` and `clear_glass_pane`.

1. Run `/reload`, then `/function voxy_ctm_qa:setup`. The setup replaces
   blocks in the test site's bounding box near world coordinates `0 160 0`.
2. Run `/function voxy_ctm_qa:view/near`. Capture the vanilla reference with
   the fixture inside the game's render distance. For a straight-on view of
   one panel, use its individual view function.
3. Lower vanilla render distance, run `/function voxy_ctm_qa:view/distant`,
   and confirm the fixture is drawn by Voxy at LOD0 before capturing it.
   Adjust camera distance or Voxy detail if needed for the target LOD.
   Check for joined edges, inside corners, the isolated tile and internal
   faces of the glass. Compare with the same features in the reference.
4. From the LOD0 view, run one panel's `edit/<panel>_remove` and then
   `edit/<panel>_add`. Confirm both the edited block and its neighbor faces
   update. Repeat the view after a resource reload and a reconnect.
5. Run `/function voxy_ctm_qa:view/coarse` and confirm the fixture uses
   the base model at LOD1+. Repeat the checks with shaders off and with
   AuramBliss selected in Oculus.

| Panel | Block |
| --- | --- |
| `create_glass` | `create:framed_glass` |
| `create_casing` | `create:andesite_casing` |
| `hexerei_wood` | `hexerei:polished_mahogany_connected` |
| `thaumaturge_stone` | `thaumaturge:stone_arcane` |
| `thaumaturge_glass` | `thaumaturge:warded_glass` |

The walls cross X=0 and Y=160. The floor panels cross Z=0 and include
an adjacent block one level higher. These coordinates exercise Voxy's
32-block section boundaries. Save the client log and screenshots for the
vanilla, LOD0 and coarser views. Record shader state, platform, render distance,
and the verified LOD for each capture.
