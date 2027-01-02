//! A long conversation beside a list of projects, for measuring an application's memory.
//!
//! The blank window says what the renderer and a window cost. An application also has text in
//! two scripts, code, large pictures and lists, and it has been used: this one reads itself
//! from the first message to the last and back before it rests, so what a reader leaves behind
//! in the caches of text, pictures and the graphics device is there when it is measured.
//!
//! `CONVERSATION_WITHOUT` leaves parts out, separated by commas, so that two runs say what the
//! part between them costs: `pictures`, `korean` (the second script and its fonts) and
//! `reading` (the walk through the messages).
//!
//! It prints `conversation: at rest` when it stops moving. From then on nothing changes, and
//! what the process holds five minutes later is what it holds on to.

use compose_rust::LaunchBuilder;
use compose_rust::asset::asset;
use compose_rust::runtime::*;
use compose_rust::schema::{AssetKind, TypeRole, Window};
use compose_rust::ui::*;
use std::sync::{LazyLock, OnceLock};
use std::time::Duration;

const MESSAGES: usize = 400;
const PROJECTS: usize = 60;
/// Every so many messages one carries a picture, as a screenshot in a conversation does.
const PICTURE_EVERY: usize = 20;
const PICTURES: usize = 4;
const PICTURE_WIDTH: u32 = 1600;
const PICTURE_HEIGHT: u32 = 1000;
/// How far the reader moves at a time, and how long they stay.
const STEP: usize = 8;
const STAY: Duration = Duration::from_millis(200);

/// Whether the run leaves `part` out.
fn without(part: &str) -> bool {
    static LEFT_OUT: LazyLock<String> =
        LazyLock::new(|| std::env::var("CONVERSATION_WITHOUT").unwrap_or_default());
    LEFT_OUT.split(',').any(|left_out| left_out == part)
}

/// The pictures, different ones, as PNG files of 1600 by 1000 pixels.
fn picture(index: usize) -> u32 {
    static FILES: [OnceLock<Vec<u8>>; PICTURES] = [const { OnceLock::new() }; PICTURES];
    let file = FILES[index].get_or_init(|| png(PICTURE_WIDTH, PICTURE_HEIGHT, index as u32));
    asset(AssetKind::Png, file)
}

/// A PNG of a gradient. Its data is stored and not compressed, which needs no library.
fn png(width: u32, height: u32, seed: u32) -> Vec<u8> {
    let mut raw = Vec::with_capacity(((width * 3 + 1) * height) as usize);
    for y in 0..height {
        raw.push(0);
        for x in 0..width {
            raw.extend([(x + seed * 50) as u8, (y + seed * 90) as u8, (x ^ y) as u8]);
        }
    }
    let mut data = vec![0x78, 0x01];
    let blocks = raw.chunks(0xFFFF).count();
    for (index, block) in raw.chunks(0xFFFF).enumerate() {
        let length = block.len() as u16;
        data.push(u8::from(index + 1 == blocks));
        data.extend(length.to_le_bytes());
        data.extend((!length).to_le_bytes());
        data.extend(block);
    }
    let (mut a, mut b) = (1u32, 0u32);
    for byte in &raw {
        a = (a + u32::from(*byte)) % 65_521;
        b = (b + a) % 65_521;
    }
    data.extend(((b << 16) | a).to_be_bytes());

    let mut header = Vec::new();
    header.extend(width.to_be_bytes());
    header.extend(height.to_be_bytes());
    header.extend([8, 2, 0, 0, 0]);
    let mut file = b"\x89PNG\r\n\x1a\n".to_vec();
    for (kind, body) in [(b"IHDR", &header), (b"IDAT", &data), (b"IEND", &Vec::new())] {
        file.extend((body.len() as u32).to_be_bytes());
        let start = file.len();
        file.extend(kind);
        file.extend(body);
        let checksum = crc(&file[start..]);
        file.extend(checksum.to_be_bytes());
    }
    file
}

fn crc(bytes: &[u8]) -> u32 {
    let mut value = u32::MAX;
    for byte in bytes {
        value ^= u32::from(*byte);
        for _ in 0..8 {
            value = (value >> 1) ^ (0xEDB8_8320 & (value & 1).wrapping_neg());
        }
    }
    !value
}

fn said(index: usize) -> String {
    let kind = match index % 4 {
        0 | 3 if without("korean") => 1,
        kind => kind,
    };
    match kind {
        0 => format!(
            "{index}번째 질문입니다. 이 함수가 왜 느린지 알려 주고, 고친 뒤의 시험도 함께 보여 주세요."
        ),
        1 => format!(
            "Answer {index}. The function reads the whole file on every call, so its cost grows \
             with the file and not with the change. Keeping the lines it has already read, and \
             reading on from the last one, makes each call cost what was added. The test below \
             writes ten thousand lines and counts the reads."
        ),
        2 => format!(
            "fn lines_since(&mut self, place: u64) -> io::Result<Vec<String>> {{\n    \
             self.file.seek(SeekFrom::Start(place))?;\n    let mut text = String::new();\n    \
             self.file.read_to_string(&mut text)?;\n    self.reads += {index};\n    \
             Ok(text.lines().map(str::to_owned).collect())\n}}"
        ),
        _ => format!(
            "고친 결과 {index}: 읽은 횟수가 10,000번에서 1번으로 줄었습니다. 시험 12개가 모두 통과합니다."
        ),
    }
}

fn message(index: usize) {
    Column!(modifier = Modifier.fill_max_width(), {
        Text!(
            if index % 4 == 0 { "You" } else { "Agent" },
            type_role = TypeRole::Label
        );
        Text!(said(index), type_role = TypeRole::Body);
        if index % PICTURE_EVERY == PICTURE_EVERY - 1 && !without("pictures") {
            Image!(
                picture(index / PICTURE_EVERY % PICTURES),
                modifier = Modifier.width(480.0).height(300.0)
            );
        }
    });
}

fn app() {
    let state = remember_lazy_list_state();
    let reader = state.clone();
    launched_effect((), move || async move {
        delay(Duration::from_secs(2)).await;
        let down = (0..if without("reading") { 0 } else { MESSAGES }).step_by(STEP);
        for place in down.clone().chain(down.rev()).chain([MESSAGES - 1]) {
            reader.scroll_to_item(place, 0.0);
            delay(STAY).await;
        }
        println!("conversation: at rest");
    });
    Row!(modifier = Modifier.fill_max_width().fill_max_height(), {
        LazyColumn!(
            modifier = Modifier.width(260.0).fill_max_height(),
            content = |list| {
                list.items(PROJECTS, |index| {
                    let name = if without("korean") {
                        "Project"
                    } else {
                        "프로젝트"
                    };
                    Text!(
                        format!("{name} {index} / project-{index}"),
                        type_role = TypeRole::Body
                    );
                });
            }
        );
        Column!(modifier = Modifier.weight(1.0).fill_max_height(), {
            Text!("A long conversation", type_role = TypeRole::Title);
            LazyColumn!(
                modifier = Modifier.fill_max_width().weight(1.0),
                state = state.clone(),
                content = |list| {
                    list.items_keyed(MESSAGES, |index| format!("message-{index}"), message);
                }
            );
            TextField!(
                "",
                |_| {},
                modifier = Modifier.fill_max_width(),
                placeholder = "Message"
            );
        });
    });
}

fn main() {
    LaunchBuilder::new()
        .with_theme(compose_rust::demo_theme())
        .with_window(
            Window::new()
                .with_title("compose-rust conversation")
                .with_size(1280, 800),
        )
        .application(app);
}
