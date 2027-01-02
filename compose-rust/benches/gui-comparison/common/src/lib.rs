//! What every program of the comparison shares: the content, the scroll and the marks.

use std::io::Write;
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const WINDOW_WIDTH: f32 = 1000.0;
pub const WINDOW_HEIGHT: f32 = 700.0;
pub const TEXT_SIZE: f32 = 14.0;
pub const FORM_ROWS: usize = 30;
pub const LIST_ROWS: usize = 10_000;
pub const ROW_HEIGHT: f32 = 48.0;
pub const MESSAGES: usize = 400;

/// How long the screen stands before it scrolls, and how long it scrolls.
pub const SCROLL_AFTER: Duration = Duration::from_secs(2);
pub const SCROLL_FOR: Duration = Duration::from_secs(10);
/// Logical pixels a second: a fast read through a list, a screenful in about half a second.
pub const SCROLL_SPEED: f32 = 1500.0;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Screen {
    Blank,
    Form,
    List,
    Chat,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Run {
    pub screen: Screen,
    pub scroll: bool,
}

impl Run {
    /// What the command line asks for. Ends the program when it asks for nothing known.
    pub fn from_args() -> Self {
        Self::parse(std::env::args().skip(1)).unwrap_or_else(|| {
            eprintln!("usage: <program> blank|form|list|chat [--scroll]");
            std::process::exit(2)
        })
    }

    fn parse(args: impl Iterator<Item = String>) -> Option<Self> {
        let (mut screen, mut scroll) = (None, false);
        for arg in args {
            match arg.as_str() {
                "blank" => screen = Some(Screen::Blank),
                "form" => screen = Some(Screen::Form),
                "list" => screen = Some(Screen::List),
                "chat" => screen = Some(Screen::Chat),
                "--scroll" => scroll = true,
                _ => return None,
            }
        }
        let screen = screen?;
        if scroll && !matches!(screen, Screen::List | Screen::Chat) {
            return None;
        }
        Some(Self { screen, scroll })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Row {
    pub title: String,
    pub line: String,
    pub number: String,
}

/// Row `index` of the list. Made when it is asked for, as an application's rows come from its data.
pub fn row(index: usize) -> Row {
    const LINES: [&str; 5] = [
        "Keeping the lines it has read makes each call cost what was added",
        "읽은 줄을 기억해 두면 한 번 부를 때마다 더해진 만큼만 듭니다",
        "src/app/reader.rs:184 lines_since(place)",
        "12 passed, 0 failed, 1 ignored in 3.42 s",
        "창 크기를 바꾸는 동안 Window resize 이벤트가 두 번 옵니다",
    ];
    Row {
        title: if index % 2 == 0 {
            format!("Item {index}")
        } else {
            format!("항목 {index}")
        },
        line: LINES[index % LINES.len()].to_string(),
        number: format!("{}", (index * 7919) % 100_000),
    }
}

pub fn form_label(index: usize) -> String {
    if index % 2 == 0 {
        format!("Field {}", index + 1)
    } else {
        format!("입력 칸 {}", index + 1)
    }
}

pub fn form_button(index: usize) -> String {
    format!("Save {}", index + 1)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Body {
    Text,
    /// A block in a fixed-width font on a background of its own. Lines are not wrapped.
    Code,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Message {
    pub from: &'static str,
    pub body: Body,
    pub text: String,
}

/// Message `index` of the conversation.
pub fn message(index: usize) -> Message {
    let (body, text) = match index % 4 {
        0 => (
            Body::Text,
            format!(
                "{index}번째 질문입니다. 이 함수가 왜 느린지 알려 주고, 고친 뒤의 시험도 함께 보여 주세요."
            ),
        ),
        1 => (
            Body::Text,
            format!(
                "Answer {index}. The function reads the whole file on every call, so its cost \
                 grows with the file and not with the change. Keeping the lines it has already \
                 read, and reading on from the last one, makes each call cost what was added. \
                 The test below writes ten thousand lines and counts the reads."
            ),
        ),
        2 => (
            Body::Code,
            format!(
                "fn lines_since(&mut self, place: u64) -> io::Result<Vec<String>> {{\n    \
                 self.file.seek(SeekFrom::Start(place))?;\n    \
                 let mut text = String::new();\n    \
                 self.file.read_to_string(&mut text)?;\n    \
                 self.reads += {index};\n    \
                 Ok(text.lines().map(str::to_owned).collect())\n}}"
            ),
        ),
        _ => (
            Body::Text,
            format!(
                "고친 결과 {index}: 읽은 횟수가 10,000번에서 1번으로 줄었습니다. 시험 12개가 모두 통과합니다."
            ),
        ),
    };
    Message {
        from: if index % 4 == 0 { "You" } else { "Agent" },
        body,
        text,
    }
}

/// How far from the top the screen is, `elapsed` after the scroll started, in logical pixels.
/// It goes down and turns back at `end`, the furthest the content goes.
pub fn scroll_offset(elapsed: Duration, end: f32) -> f32 {
    if end <= 0.0 {
        return 0.0;
    }
    let gone = (elapsed.as_secs_f32() * SCROLL_SPEED) % (end * 2.0);
    if gone <= end { gone } else { end * 2.0 - gone }
}

struct Marks {
    first_frame: bool,
    scroll: Option<Instant>,
    done: bool,
    frames: Vec<u64>,
}

static MARKS: Mutex<Marks> = Mutex::new(Marks {
    first_frame: false,
    scroll: None,
    done: false,
    frames: Vec::new(),
});

fn say(line: &str) {
    let mut out = std::io::stdout().lock();
    // A reader that has gone away is no reason to end the program.
    let _ = writeln!(out, "{line}").and_then(|()| out.flush());
}

fn now() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |since| since.as_nanos())
}

/// A picture was made. Call it once for each, at the latest point the library gives.
pub fn frame() {
    let mut marks = MARKS.lock().unwrap();
    if !marks.first_frame {
        marks.first_frame = true;
        say(&format!("mark first-frame {}", now()));
    }
    if let (Some(start), false) = (marks.scroll, marks.done) {
        marks.frames.push(start.elapsed().as_nanos() as u64);
    }
}

/// The first picture was made at `unix_ns`, for a page that reads its own clock.
pub fn first_frame_at(unix_ns: u128) {
    let mut marks = MARKS.lock().unwrap();
    if !marks.first_frame {
        marks.first_frame = true;
        say(&format!("mark first-frame {unix_ns}"));
    }
}

/// The times of a page's pictures since the scroll started, in place of what [`frame`] saw.
/// Called before [`scroll_end`].
pub fn frames_from(frames: Vec<u64>) {
    MARKS.lock().unwrap().frames = frames;
}

/// The scroll begins. Returns the moment to give [`scroll_offset`] the time since.
pub fn scroll_start() -> Instant {
    let mut marks = MARKS.lock().unwrap();
    let start = Instant::now();
    marks.scroll = Some(start);
    marks.frames.reserve(4096);
    say(&format!("mark scroll-start {}", now()));
    start
}

/// The scroll is over. `readable` is false for a library whose frames an application cannot see.
pub fn scroll_end(readable: bool) {
    let mut marks = MARKS.lock().unwrap();
    if marks.done {
        return;
    }
    marks.done = true;
    say(&format!("mark scroll-end {}", now()));
    if readable {
        let frames: Vec<String> = marks.frames.iter().map(u64::to_string).collect();
        say(&format!("frames {}", frames.join(" ")));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(line: &str) -> Option<Run> {
        Run::parse(line.split_whitespace().map(str::to_owned))
    }

    #[test]
    fn the_command_line_names_one_screen() {
        assert_eq!(
            parse("list --scroll"),
            Some(Run {
                screen: Screen::List,
                scroll: true
            })
        );
        assert_eq!(
            parse("blank"),
            Some(Run {
                screen: Screen::Blank,
                scroll: false
            })
        );
        for wrong in [
            "",
            "--scroll",
            "form --scroll",
            "blank --scroll",
            "list --fast",
        ] {
            assert_eq!(parse(wrong), None, "{wrong}");
        }
    }

    #[test]
    fn the_scroll_goes_down_and_turns_back_at_the_end() {
        assert_eq!(scroll_offset(Duration::ZERO, 3000.0), 0.0);
        assert_eq!(scroll_offset(Duration::from_secs(1), 3000.0), 1500.0);
        assert_eq!(scroll_offset(Duration::from_secs(2), 3000.0), 3000.0);
        assert_eq!(scroll_offset(Duration::from_secs(3), 3000.0), 1500.0);
        assert_eq!(scroll_offset(Duration::from_secs(1), 0.0), 0.0);
    }

    #[test]
    fn the_content_has_every_kind_and_is_the_same_each_time() {
        assert_eq!(row(1), row(1));
        assert_eq!(message(2).body, Body::Code);
        assert!(message(0).text.contains("질문") && message(1).text.is_ascii());
    }
}
