//! The registered fonts check: fonts handed over as bytes, the way a page's `@font-face`
//! arrives, drawn by the platform's own text stack.
//!
//! Android reads a font through its own loader rather than through Skia, so what the other
//! renderers prove in their test suites has to be seen on a phone: an icon font's private use
//! glyph drawn in that font, a variable font at two weights drawn at two widths, and bytes
//! that are not a font refused with a report rather than drawn in the system face.
//! `scripts/fr48-android-device-check.sh` opens this screen over adb, takes its picture and
//! reads the reports from the log.
//!
//! The fonts are built here rather than shipped, so the check carries no font file and no
//! licence, and what each glyph is, and how wide, is written down beside the screen that
//! draws it. Every glyph is a solid block from the origin to its advance, so its width on
//! the screen says which face drew it.

use compose_rust::asset::register_owned;
use compose_rust::runtime::*;
use compose_rust::schema::AssetKind;
use compose_rust::ui::*;
use compose_rust::{FontRef, FontRefs, GenericFamily};

use crate::{header, reading, steps};

/// Where codicon puts its first glyph, and where the icon face puts its block.
pub(crate) const ICON_GLYPH: &str = "\u{EA60}";

/// The size every sample line is drawn at, large enough to read off a screenshot.
const SIZE: f32 = 48.0;

/// The ids this screen registered, kept for the life of the process: the same bytes are the
/// same id, so coming back to the screen registers nothing new.
#[derive(Clone, Copy)]
struct Fonts {
    icon: u32,
    variable: u32,
    garbage: u32,
    woff: u32,
}

impl Fonts {
    fn register() -> Self {
        let latin = tiny_font::build(0xEA60, "Owner Checks Latin", 400, 1000);
        // A readable face behind the signature of WOFF: what a Host sends when it forgot to
        // decompress. Refused on every platform, including those whose loader reads WOFF.
        let mut woff = b"wOFF".to_vec();
        woff.extend_from_slice(&latin[4..]);
        Self {
            icon: register_owned(
                AssetKind::Font,
                tiny_font::build(0xEA60, "Owner Checks Icons", 400, 1500),
            ),
            variable: register_owned(AssetKind::Font, tiny_font::build_variable()),
            garbage: register_owned(AssetKind::Font, b"owner checks: not a font".to_vec()),
            woff: register_owned(AssetKind::Font, woff),
        }
    }
}

pub(crate) fn fonts_page() {
    let fonts = remember(Fonts::register);
    header(
        "Registered fonts",
        "Fonts handed over as bytes are drawn in themselves, at the weight asked for, and bytes that are not a font are refused.",
    );
    steps(
        "Check",
        &[
            "The first line is one solid block one and a half times as wide as it is tall, not an empty box and not a question mark.",
            "The second line, at weight 300, is a block exactly as wide as it is tall. The third, at weight 700, is clearly wider: 1.8 times its height.",
            "The log holds one protocol error for each refused id below, and the application is still running.",
        ],
    );
    let icon = remember(move || {
        FontRefs::new([
            FontRef::Asset(fonts.icon),
            FontRef::Generic(GenericFamily::SansSerif),
        ])
    });
    let variable = remember(move || FontRefs::new([FontRef::Asset(fonts.variable)]));
    Text!(
        ICON_GLYPH,
        type_role = TypeRole::None,
        font = icon.clone(),
        font_size = SIZE
    );
    Text!(
        "A",
        type_role = TypeRole::None,
        font = variable.clone(),
        font_size = SIZE,
        font_weight = 300
    );
    Text!(
        "A",
        type_role = TypeRole::None,
        font = variable.clone(),
        font_size = SIZE,
        font_weight = 700
    );
    reading(format!(
        "Icon {}, variable {}, refused: garbage {}, WOFF {}",
        fonts.icon, fonts.variable, fonts.garbage, fonts.woff
    ));
}

/// TrueType fonts with one glyph, a solid block, at `A` and at one other code point.
///
/// The same faces the renderer's own font tests build, written out table by table.
pub(crate) mod tiny_font {
    const UNITS_PER_EM: i32 = 1000;
    const LATIN_A: i32 = 0x41;

    /// A static face with its block `advance` units wide at `A` and `code_point`.
    pub(crate) fn build(code_point: i32, family: &str, weight: i32, advance: i32) -> Vec<u8> {
        assemble(vec![
            ("OS/2", os2(code_point, weight, advance)),
            ("cmap", cmap(code_point)),
            ("glyf", glyf(advance)),
            ("head", head(advance)),
            ("hhea", hhea(advance)),
            ("hmtx", hmtx(advance)),
            ("loca", loca()),
            ("maxp", maxp()),
            ("name", name(family, false)),
            ("post", post()),
        ])
    }

    /// A variable face with a `wght` axis from 100 to 900, default 400, whose block is
    /// 1.2 em at the default, 0.6 em at 100 and 2.2 em at 900, linearly between. At 300 it is
    /// 1.0 em and at 700 it is 1.8 em.
    pub(crate) fn build_variable() -> Vec<u8> {
        let (default_advance, delta_at_min, delta_at_max) = (1200, -600, 1000);
        let max_advance = default_advance + delta_at_max;
        assemble(vec![
            ("HVAR", hvar(delta_at_min, delta_at_max)),
            ("OS/2", os2(0xEA60, 400, default_advance)),
            ("cmap", cmap(0xEA60)),
            ("fvar", fvar(100, 400, 900)),
            ("glyf", glyf(default_advance)),
            ("gvar", gvar(delta_at_min, delta_at_max)),
            ("head", head(max_advance)),
            ("hhea", hhea(max_advance)),
            ("hmtx", hmtx(default_advance)),
            ("loca", loca()),
            ("maxp", maxp()),
            ("name", name("Owner Checks Variable", true)),
            ("post", post()),
        ])
    }

    /// Big-endian writes into one table.
    #[derive(Default)]
    struct Table(Vec<u8>);

    impl Table {
        fn u8(&mut self, value: u8) -> &mut Self {
            self.0.push(value);
            self
        }

        fn short(&mut self, value: i32) -> &mut Self {
            self.0.extend_from_slice(&(value as u16).to_be_bytes());
            self
        }

        fn int(&mut self, value: u32) -> &mut Self {
            self.0.extend_from_slice(&value.to_be_bytes());
            self
        }

        fn bytes(&mut self, value: &[u8]) -> &mut Self {
            self.0.extend_from_slice(value);
            self
        }

        fn finish(&mut self, size: usize) -> Vec<u8> {
            assert_eq!(self.0.len(), size, "a table was declared at {size} bytes");
            std::mem::take(&mut self.0)
        }
    }

    fn padded(size: usize) -> usize {
        size.div_ceil(4) * 4
    }

    fn checksum(data: &[u8]) -> u32 {
        let mut padded_data = data.to_vec();
        padded_data.resize(padded(data.len()), 0);
        padded_data
            .chunks(4)
            .map(|word| u32::from_be_bytes([word[0], word[1], word[2], word[3]]))
            .fold(0u32, u32::wrapping_add)
    }

    fn assemble(mut tables: Vec<(&str, Vec<u8>)>) -> Vec<u8> {
        tables.sort_by(|a, b| a.0.cmp(b.0));
        let count = tables.len();
        let mut power = 1;
        let mut selector = 0;
        while power * 2 <= count {
            power *= 2;
            selector += 1;
        }
        let mut out = Table::default();
        out.int(0x0001_0000)
            .short(count as i32)
            .short((power * 16) as i32)
            .short(selector)
            .short((count * 16 - power * 16) as i32);
        let mut offset = 12 + 16 * count;
        for (tag, data) in &tables {
            out.bytes(tag.as_bytes())
                .int(checksum(data))
                .int(offset as u32)
                .int(data.len() as u32);
            offset += padded(data.len());
        }
        for (_, data) in &tables {
            out.bytes(data);
            for _ in data.len()..padded(data.len()) {
                out.u8(0);
            }
        }
        out.0
    }

    fn head(advance: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.int(0x0001_0000)
            .int(0x0001_0000)
            .int(0)
            .int(0x5F0F_3CF5)
            .short(0x000B)
            .short(UNITS_PER_EM)
            .bytes(&[0; 16])
            .short(0)
            .short(0)
            .short(advance)
            .short(800)
            .short(0)
            .short(8)
            .short(2)
            .short(0)
            .short(0);
        t.finish(54)
    }

    fn hhea(advance: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.int(0x0001_0000)
            .short(800)
            .short(-200)
            .short(0)
            .short(advance)
            .short(0)
            .short(0)
            .short(advance)
            .short(1)
            .short(0)
            .short(0);
        for _ in 0..4 {
            t.short(0);
        }
        t.short(0).short(2);
        t.finish(36)
    }

    fn maxp() -> Vec<u8> {
        let mut t = Table::default();
        t.int(0x0001_0000)
            .short(2)
            .short(4)
            .short(1)
            .short(0)
            .short(0)
            .short(2);
        for _ in 0..8 {
            t.short(0);
        }
        t.finish(32)
    }

    /// The empty `.notdef` and the block, with no side bearing.
    fn hmtx(advance: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(UNITS_PER_EM / 2).short(0).short(advance).short(0);
        t.finish(8)
    }

    /// One contour, four points on the curve, from the origin to the advance by 800 units.
    fn glyf(advance: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(1)
            .short(0)
            .short(0)
            .short(advance)
            .short(800)
            .short(3)
            .short(0);
        for _ in 0..4 {
            t.u8(1);
        }
        for value in [0, advance, 0, -advance, 0, 0, 800, 0, 0] {
            t.short(value);
        }
        t.finish(36)
    }

    /// Short offsets, in halves: `.notdef` is empty and the block takes all 36 bytes.
    fn loca() -> Vec<u8> {
        let mut t = Table::default();
        t.short(0).short(0).short(18);
        t.finish(6)
    }

    /// One Windows Unicode subtable: `A` and `code_point` to the block, all else to nothing.
    fn cmap(code_point: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(0).short(1).short(3).short(1).int(12);
        for value in [
            4,
            40,
            0,
            6,
            4,
            1,
            2,
            LATIN_A,
            code_point,
            0xFFFF,
            0,
            LATIN_A,
            code_point,
            0xFFFF,
            (1 - LATIN_A) & 0xFFFF,
            (1 - code_point) & 0xFFFF,
            1,
            0,
            0,
            0,
        ] {
            t.short(value);
        }
        t.finish(52)
    }

    fn utf16be(text: &str) -> Vec<u8> {
        text.encode_utf16().flat_map(u16::to_be_bytes).collect()
    }

    fn name(family_name: &str, weight_axis: bool) -> Vec<u8> {
        let family = utf16be(family_name);
        let style = utf16be("Regular");
        let mut records = vec![(1, family.clone(), 0), (2, style.clone(), family.len())];
        if weight_axis {
            records.push((256, utf16be("Weight"), family.len() + style.len()));
        }
        let strings: usize = records.iter().map(|record| record.1.len()).sum();
        let header = 6 + 12 * records.len();
        let mut t = Table::default();
        t.short(0).short(records.len() as i32).short(header as i32);
        for (id, text, at) in &records {
            t.short(3)
                .short(1)
                .short(0x409)
                .short(*id)
                .short(text.len() as i32)
                .short(*at as i32);
        }
        for (_, text, _) in &records {
            t.bytes(text);
        }
        t.finish(header + strings)
    }

    /// One `wght` axis and no named instances.
    fn fvar(min: i32, default: i32, max: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(1)
            .short(0)
            .short(16)
            .short(2)
            .short(1)
            .short(20)
            .short(0)
            .short(8);
        t.bytes(b"wght")
            .int((min as u32) << 16)
            .int((default as u32) << 16)
            .int((max as u32) << 16)
            .short(0)
            .short(256);
        t.finish(36)
    }

    /// Horizontal metric variations: the block's advance moves along `wght`.
    fn hvar(delta_at_min: i32, delta_at_max: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(1).short(0).int(20).int(0).int(0).int(0);
        t.short(1).int(12).short(1).int(28);
        t.short(1).short(2);
        for value in [-0x4000, -0x4000, 0, 0, 0x4000, 0x4000] {
            t.short(value);
        }
        for value in [2, 2, 2, 0, 1, 0, 0, delta_at_min, delta_at_max] {
            t.short(value);
        }
        t.finish(66)
    }

    /// Glyph variations: the block's right edge and right phantom point move along `wght`.
    fn gvar(delta_at_min: i32, delta_at_max: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(1)
            .short(0)
            .short(1)
            .short(2)
            .int(26)
            .short(2)
            .short(0)
            .int(30);
        t.short(0).short(0).short(24);
        t.short(-0x4000).short(0x4000);
        t.short(2).short(12);
        t.short(18).short(0);
        t.short(18).short(1);
        for delta in [delta_at_min, delta_at_max] {
            t.u8(0x47);
            for value in [0, delta, delta, 0, 0, delta, 0, 0] {
                t.short(value);
            }
            t.u8(0x87);
        }
        t.finish(78)
    }

    fn post() -> Vec<u8> {
        let mut t = Table::default();
        t.int(0x0003_0000).int(0).short(-100).short(50).int(0);
        for _ in 0..4 {
            t.int(0);
        }
        t.finish(32)
    }

    fn os2(code_point: i32, weight: i32, advance: i32) -> Vec<u8> {
        let mut t = Table::default();
        t.short(4).short(advance).short(weight).short(5).short(0);
        for value in [650, 600, 0, 75, 650, 600, 0, 350, 50, 300] {
            t.short(value);
        }
        t.short(0);
        for _ in 0..10 {
            t.u8(0);
        }
        // Bit 0 of the Unicode ranges is Basic Latin, and bit 60 the Private Use Area.
        t.int(1).int(1 << 28).int(0).int(0);
        t.bytes(b"NONE");
        // fsSelection: regular.
        t.short(0x0040)
            .short(LATIN_A)
            .short(code_point)
            .short(800)
            .short(-200)
            .short(0)
            .short(800)
            .short(200)
            .int(1)
            .int(0)
            .short(500)
            .short(700)
            .short(0)
            .short(32)
            .short(1);
        t.finish(96)
    }
}
