# Bundled data assets

Inventory of the data files shipped in the APK (`engine/spektra-core/src/main/assets/spektra/`)
and their provenance. Referenced from [`NOTICE.md`](../NOTICE.md); the wider component list is
[`THIRD_PARTY.md`](THIRD_PARTY.md).

| Path | What it is | Origin | License |
|---|---|---|---|
| `profiles/*.json` | Film and print-paper profiles. Stock-profile set originates from spektrafilm; `cinestill_800t.json` is derived from spektrafilm's Kodak Vision3 500T profile with only descriptive tags changed (`tools/upstream/derive_profiles.py`). | https://github.com/andreavolpato/spektrafilm (pin `c1d0e44`, see `tools/upstream/upstream_pin.json`) | GPL-3.0 |
| `profiles/kodak_tri_x_400.json`, `kodak_tmax_100.json`, `ilford_hp5_plus_400.json`, `fujifilm_neopan_acros_100_ii.json`, `ilford_multigrade_iv_rc.json` | Black-and-white film profiles and the Multigrade paper profile, built from manufacturers' published datasheets; unmodified. | Hanze Qiu, https://github.com/JamesQiu2005 | GPL-3.0 |
| `luts/spectral_upsampling/irradiance_xy_tc.npy` | Spectral-upsampling irradiance LUT. | spektrafilm | GPL-3.0 |
| `icc/ellelstone/*.icc` | ACES and linear-sRGB ICC profiles. | Elle Stone, https://github.com/ellelstone/elles_icc_profiles | CC BY-SA 3.0 (`icc/ellelstone/LICENSE-CC-BY-SA-3.0`) |
| `icc/saucecontrol/*.icc` | sRGB, Adobe-compatible, ProPhoto and Rec.2020 v4 ICC profiles. | Clinton Ingram, https://github.com/saucecontrol/Compact-ICC-Profiles | MIT (`icc/saucecontrol/LICENSE-MIT`) |
| `catalog.json`, `presets.json`, `filters/neutral_print_filters.json` | App catalogue, built-in presets, neutral print filter table. | This project (origin of the filter table to be confirmed by the maintainer) | GPL-3.0 |

Film and paper brand names (Kodak, Fujifilm, Ilford, CineStill, Portra, Tri-X, ...) are
trademarks of their owners and are used nominatively to name the published data a profile was
built from.

Test-only data (not shipped): `tools/parity/goldens/**` and
`engine/spektra-core/src/main/cpp/tests/*.bin` are reference vectors produced by the generators
in `tools/parity/` from the spektrafilm oracle and colour-science (BSD-3-Clause); see
`tools/parity/README.md`.
