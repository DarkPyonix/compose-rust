# compose-rust

[![Test](https://github.com/DarkPyonix/compose-rust/actions/workflows/test.yml/badge.svg)](https://github.com/DarkPyonix/compose-rust/actions/workflows/test.yml)
[![Native renderer test](https://github.com/DarkPyonix/compose-rust/actions/workflows/test-native-renderer.yml/badge.svg)](https://github.com/DarkPyonix/compose-rust/actions/workflows/test-native-renderer.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](../../LICENSE)
[![Rust 1.85+](https://img.shields.io/badge/rust-1.85%2B-orange.svg)](https://www.rust-lang.org)

[English](../../README.md) · **한국어**

**Rust로 Compose 모양의 UI를 쓰면, AOT 컴파일된 Compose 렌더러가 그립니다.**

*웹뷰도, 동봉된 JVM도 없는 네이티브 UI. 데스크톱 앱 하나는 실행 파일 하나입니다.*

compose-rust는 네 가지를 합친 것입니다.

- **Compose 모양의 Rust API.** 슬롯 테이블과 recomposition 런타임을 갖추며, 0.0.2에
  들어 있습니다([현재 상태](#-현재-상태) 참고). composable은 함수이고, 위젯은 Compose
  이름을 가진 호출이며, 상태는 `remember`에 두고, 상태가 바뀌면 그 상태를 읽은 스코프만 다시
  실행됩니다. 무엇이 바뀌었는지 트리를 비교해서 찾지 않습니다.
- **좁은 C ABI 경계와 스키마.** 위젯, 속성, 레코드를 Rust에서 한 번 정의하고, Kotlin 타입과
  플랫폼 심은 그 정의에서 생성합니다. 손으로 쓰지 않습니다.
- **AOT 컴파일된 Compose 렌더러.** 데스크톱과 iOS는 Kotlin/Native로 컴파일하고, 브라우저는
  Kotlin/Wasm, Android는 Android 라이브러리입니다. 그리기와 입력은 Compose 자신의 텍스트 레이아웃, 위젯,
  플랫폼 IME가 맡습니다. 데스크톱 창과 그 입력, IME, 메뉴, 크롬, 리사이즈는 Compose 포크
  [thisisthepy/compose-multiplatform-core-extended](https://github.com/thisisthepy/compose-multiplatform-core-extended)가
  제공합니다.
- **웹뷰 없음, 동봉된 JVM 없음.** 데스크톱 애플리케이션은 시스템 라이브러리만 링크하는 실행 파일
  하나입니다. 0.0.2부터 macOS와 Linux(x64, arm64)는 Kotlin/Native 정적 아카이브를 내려받고,
  빌드가 그것을 실행 파일 안에 링크합니다. CI가 세 대상 모두에서 그 결과를 확인합니다. Windows는
  Kotlin/Native 정적 아카이브가 게시될 때까지 애플리케이션 옆에 놓이는 GraalVM 네이티브 이미지 공유
  라이브러리를 내려받습니다([#24](https://github.com/DarkPyonix/compose-rust/issues/24)). 체크아웃에서
  빌드하면 Windows Kotlin/Native 렌더러도 이미 MSVC가 링크한 실행 파일 하나가 됩니다.

---

## 🚦 현재 상태

**0.0.x는 이름을 확보하고 렌더러를 배포하는 단계입니다.** API는 바뀝니다.

0.0.2 크레이트에 있는 것:

- **작성 API.** `#[Composable]`, `remember`, 상태와 effect, `Recomposer`, `launch`, 그리고
  위젯마다 하나씩인 함수와 호출 매크로입니다([#23](https://github.com/DarkPyonix/compose-rust/issues/23), [#64](https://github.com/DarkPyonix/compose-rust/issues/64)).
  0.0.2에서 새로 들어왔고, 애니메이션도 함께 있습니다. `Modifier.graphics_layer`, `Modifier.alpha`,
  그리고 `animate_float_as_state`, `animate_color_as_state`, `animate_offset_as_state` 이며, 그 값은
  `Modifier.animated_alpha`, `animated_background`, `animated_offset` 에 줍니다. 목표값이 바뀔 때마다
  전환 하나를 보내고 렌더러가 자기 시계로 재생하며, 재생하는 동안 아무것도 다시 compose되지
  않습니다([애니메이션](https://darkpyonix.dev/compose-rust/ko/writing-ui.html#animation)).
  1.0 전의 API라 아직 바뀔 수 있고, **2026-11-14로 계획된 1.0.0**부터 안정됩니다.
- **경계.** 렌더러가 부르는 `compose_rust_host_*` C 함수들, `Host`, `LaunchBuilder`,
  `launch_runtime`, 그리고 워커 스레드에서 프레임을 깨우는 `request_frame_from_worker`.
- **프로토콜.** 고정 레이아웃 mutation 레코드. 배치 버퍼 하나에 쓰이고 렌더러가 그 자리에서
  읽으며, 핫 패스에 직렬화 포맷이 없습니다.
- **스키마.** 위젯, 속성, Modifier, 디자인 역할, `Theme`, `DesignSystem`, 그리고 서로 다른
  스키마로 빌드된 Host와 렌더러가 함께 돌지 못하게 막는 스키마 해시. `codegen` 바이너리가 여기서
  Kotlin 쪽을 생성합니다.
- **`Runtime` 트레이트.** 트리를 만드는 쪽이 구현하는 인터페이스입니다. 그 주변의 타입도 있습니다:
  에셋, 커스텀 드로잉, 입력 이벤트, 알림, 메시지, 팔레트, 창 크기 클래스.
- **그리기, 변환, 애니메이션.** 0.0.2에서 새로 들어왔습니다. HTML/CSS 그리기 원소(`AbsoluteBox` 와
  Modifier `RequiredSize`, `BorderEach`, `CornerEach`, `Shadow`, `Clip`, `Alpha`), 2D CSS 변환을
  위한 `Transform` Modifier, 그리고 렌더러가 스스로 재생하는 애니메이션(`StartAnimation`,
  `ControlAnimation`, `AnimationEvent`, `ReducedMotionChanged`)입니다. 레이아웃 컨테이너의 글자
  색은 그 안의 텍스트가 물려받고, 테두리 색도 애니메이션할 수 있습니다.
- **렌더러 다운로드.** 빌드 스크립트가 대상 플랫폼에 맞는 미리 빌드된 렌더러를 받아 검증하고
  링크합니다([시작하기](#-시작하기) 참고).

### 생김새

```rust
use compose_rust::runtime::*;
use compose_rust::ui::*;

#[Composable]
fn counter() {
    let count = remember(|| mutable_state_of(0));
    Column!(modifier = Modifier.padding(16.0).fill_max_width(), {
        Text!(format!("Count: {}", count.get()), type_role = TypeRole::Title);
        Button!("Increment", move || count.update(|count| *count += 1));
    });
}

fn main() {
    compose_rust::launch(counter);
}
```

위젯은 문장 하나입니다. `Text!("Hello")`는 호출이 놓인 자리에 글을 구성합니다. 위젯마다 함수와
같은 이름의 호출 매크로가 있습니다. 매크로는 위젯이 없으면 안 되는 것과 핸들러를 위치로, Compose가
이름 붙은 인자로 받는 것을 `name = value`로, 컨테이너의 자식을 끝의 `{ ... }` 블록으로 받습니다. `#[Composable]`이 그룹을
넣으므로 그룹을 손으로 쓰지 않으며, 분기, 조기 `return`, `?`, 되감기를 지나도 그룹이 맞게 닫힙니다.
이름은 Compose를 따릅니다. 위젯 어휘는 스키마에 있는 그것 하나이고, 두 번 정의하지 않습니다. 나머지는
[가이드](https://darkpyonix.dev/compose-rust/ko/writing-ui.html)에 있습니다.

> 🧩 **Dioxus와 `rsx!`가 좋다면** [dioxus-compose](https://github.com/DarkPyonix/dioxus-compose)를 쓰십시오. compose-rust 위에서 돌고, HTML/CSS `rsx!`와 Compose 위젯 `rsx!`를 모두 지원합니다.

### 설계했고 아직 develop에 없는 것

아래 항목은 설계와 합의가 끝났지만, `develop`의 크레이트에도 렌더러에도 들어 있지 않습니다.
작업이 있는 것은 열린 풀 리퀘스트나 브랜치에 있습니다.

| 항목 | 상태 | 이슈 | 진행 중인 작업 |
|---|---|---|---|
| 3D 변환 | 계획 | [#105](https://github.com/DarkPyonix/compose-rust/issues/105) | 없음 |
| HTML 텍스트 속성과 측정 호출 | 부분 | [#106](https://github.com/DarkPyonix/compose-rust/issues/106) | `feat/measure-call` 브랜치 |
| OS 글자 크기와 앱 확대 | 부분 | [#68](https://github.com/DarkPyonix/compose-rust/issues/68) | [#77](https://github.com/DarkPyonix/compose-rust/pull/77)(데스크톱의 OS 글자 크기만) |
| 동작 키(조밀한 키패드 버튼) | 부분 | [#57](https://github.com/DarkPyonix/compose-rust/issues/57) | [#76](https://github.com/DarkPyonix/compose-rust/pull/76) |
| 막대 제목을 플랫폼 캡션에 맡기기 | 계획 | [#79](https://github.com/DarkPyonix/compose-rust/issues/79) | 없음 |
| 디자인 시스템을 시스템별 라이브러리와 적응형 층으로 나누기 | 부분 | [#39](https://github.com/DarkPyonix/compose-rust/issues/39) | Compose 포크의 `chore/thisisthepy-coordinates` 브랜치 |
| 내려받는 기본값으로서의 Windows Kotlin/Native 렌더러 | 부분: 체크아웃에서 빌드됨 | [#24](https://github.com/DarkPyonix/compose-rust/issues/24) | [#174](https://github.com/DarkPyonix/compose-rust/pull/174) |
| 시스템 색 구성표가 바뀌었다는 이벤트 | 제안, 승인 대기 | [#97](https://github.com/DarkPyonix/compose-rust/issues/97) | 없음 |
| 노드마다 포커스를 얻은 이벤트와 키를 뗀 이벤트 | 제안, 승인 대기 | [#98](https://github.com/DarkPyonix/compose-rust/issues/98) | 없음 |

---

## 🖥 플랫폼

| 플랫폼 | 상태 | 렌더러 |
|---|---|---|
| 🍎 **macOS (arm64)** | **처음부터 끝까지 동작** | 실행 파일 안에 링크되는 Kotlin/Native 렌더러이고, 포크의 AppKit 창에 Metal로 그립니다. 0.0.2는 그것을 빌드가 실행 파일 안에 링크하는 정적 아카이브로 배포하므로, 앱은 실행 파일 하나입니다. 기본적인 한글 IME 입력은 동작하고, IME 체크리스트 전체는 아직 끝나지 않았습니다 |
| 🐧 Linux (x64, arm64) | 빌드되고 시작됨 | Kotlin/Native 렌더러이고, 포크의 X11 창에 GLX로 그립니다. arm64는 x64에서 교차 컴파일합니다. 0.0.2는 그것을 빌드가 실행 파일 안에 링크하는 정적 아카이브로 배포합니다. CI에서 그것으로 빌드한 애플리케이션은 libc, X11, GL, fontconfig, C++ 런타임(arm64는 EGL 포함)만 부르는 실행 파일 하나이고, 빈 디렉터리에 혼자 복사해도 Xvfb에서 그립니다. 사람이 직접 써 본 적은 아직 없습니다 |
| 🪟 Windows (x64) | 빌드되고 시작됨 | 내려받는 것은 GraalVM 네이티브 이미지이고, 렌더러가 바뀔 때마다 스모크 테스트를 합니다. 체크아웃에서는 Kotlin/Native 렌더러를 MSVC가 실행 파일 하나로 링크하며, CI가 확인합니다. 정적 아카이브가 게시되면 그것을 내려받습니다([#24](https://github.com/DarkPyonix/compose-rust/issues/24)). arm64 빌드는 없습니다. Kotlin/Native에는 `mingwArm64` 대상이 없고([KT-73917](https://youtrack.jetbrains.com/issue/KT-73917)) GraalVM 네이티브 이미지도 Windows는 x64만 지원하므로 만들 수 없습니다. 2026-11-13에 확인했습니다([#21](https://github.com/DarkPyonix/compose-rust/issues/21)). Windows on Arm 기기는 시스템의 x64 에뮬레이션으로 x64 실행 파일을 돌리며, 아직 아무도 시험해 보지 않았습니다 |
| 📱 iOS | 빌드되고 시작됨 | 같은 C 심볼을 내보내는 Kotlin/Native 정적 아카이브. XCFramework로 릴리스합니다 |
| 🤖 Android | **처음부터 끝까지 동작** | Kotlin Activity가 프로세스와 루프를 갖고, Rust는 cdylib이며, 양쪽 JNI 심은 스키마에서 생성됩니다. 크레이트가 렌더러의 Kotlin 소스를 싣고 있고, 빌드 스크립트가 그것을 Gradle 프로젝트에 풀어 놓습니다 |
| 🌐 Web (wasm) | **처음부터 끝까지 동작** | `WebAssembly.Memory` 하나를 Kotlin/Wasm 모듈이 갖고 Rust 모듈이 가져다 쓰므로, 배치는 쓰인 자리에서 읽힙니다. 두 모듈 사이의 호출에는 JavaScript가 없습니다. 렌더러에서 Host로 가는 호출은 생성된 작은 wasm 트램펄린(두 모듈이 모두 생긴 뒤 채우는 테이블을 거치는 `call_indirect`)을 거치며 Safari 26.5에서 4.35 ns, Chrome 154에서 7.11 ns로 측정되었습니다(JavaScript 포워더는 12.45 ns, 25.57 ns). Host에서 렌더러로는 wasm import를 렌더러의 export에 그대로 묶습니다 |

### 실제 무게

notepad 샘플을 릴리스로 빌드하고 스트립한 것이며, Kotlin/Native 렌더러를 링크했습니다(0.0.2가 macOS와 Linux에 배포하는 렌더러). 실행 파일 하나입니다: 옆에 놓이는 런타임도,
안에 든 가상 머신도 없고, 링크된 것은 시스템 라이브러리뿐입니다.

| 플랫폼 | 실행 파일 | 실제 점유 메모리 |
|---|---|---|
| macOS (arm64) | **28.76 MB** | **35.1 MB** |
| Linux (x86-64) | **37.93 MB** | 아직 재지 않음 |
| Windows | 아직 재지 않음 | 아직 재지 않음 |

비교하자면, 렌더러가 아직 자바 런타임을 싣고 있던 시절 macOS의 같은 종류 앱은 파일 넷, 93.1 MB였고
실제 점유는 56 MB였습니다. 브라우저에서는 렌더러와 Skia를 합쳐 gzip으로 6.95 MB입니다.

---

## 🏗 동작 방식

```
┌──────────────────────── Host (Rust) ────────────────────────┐
│  your code                                                  │
│  composables: slot table, recomposer (Runtime)              │
│  compose-rust: schema, fixed-layout records, one batch      │
└──────────────────────────────┬──────────────────────────────┘
                               │
              synchronous, same-thread direct calls
              primitives, pointers and lengths only
                               │
┌──────────────────────────────┴──────────────────────────────┐
│  generated shims (C exports, JNI, wasm)                     │
│  protocol decoder ──► node table                            │
│  schema interpreter ──► Compose ──► the fork's window       │
└──────────────────── Renderer (Kotlin, AOT) ─────────────────┘
```

**Rust가 UI를 기술하고, Compose가 해석합니다.** Rust는 Compose API를 직접 부르지 않습니다. 트리는
고정 레이아웃 레코드라는 값으로 건너가고, Kotlin 쪽의 범용 인터프리터가 그것을 실제 Compose 트리로
만듭니다. Cash App의 Redwood와 Jetpack Glance가 같은 패턴을 씁니다.

**경계는 동기이고, 한 스레드 위에 있습니다.** Host는 렌더러의 UI 스레드에서 돌고, 두 쪽은 서로를
직접 호출합니다. JSI가 React Native의 옛 브리지를 대체한 방식과 같습니다. 큐도 스레드 홉도 없으므로
이벤트 핸들러는 같은 호출 안에서 결과를 돌려줄 수 있습니다(예: 키 입력을 소비했는지). 무거운 일은
Host 워커 스레드에서 돌며, 워커는 상태를 갱신하고 프레임을 요청합니다. 애플리케이션 코드는 경계
함수를 부르지 않습니다.

**넘어가는 것은 primitive, 포인터, 길이뿐입니다.** Kotlin 타입이 Rust의 단일 정의에서 생성되므로
그 선 위에서 타입 안전이 돌아오고, 두 쪽이 어긋나면 스키마 해시가 빌드를 실패시킵니다.

**창은 Compose 포크의 것입니다.** 데스크톱 창, 입력, IME, 메뉴, 크롬, 리사이즈, 접근성은
[thisisthepy/compose-multiplatform-core-extended](https://github.com/thisisthepy/compose-multiplatform-core-extended)의
`extended/window` 아래, 이 저장소가 고정한 커밋에 있습니다. 렌더러에는 창과 이어 주는 코드만 남으므로,
창에 관한 수정은 포크에서 하고 이 저장소는 고정 커밋을 옮깁니다.

**UI 로컬 상태는 Kotlin에 있습니다.** `TextField`는 비제어이고, IME 조합 중인 텍스트는 Rust를
왕복하지 않습니다. 스크롤 위치, 포커스, 애니메이션 상태도 렌더러의 것입니다.

---

## 🎨 디자인 시스템

Material 3, Apple HIG, Fluent, Liquid Glass를 비롯한 디자인 시스템 일곱 개를 애플리케이션마다
고릅니다. 위젯은 역할(색, 글꼴, 모양, 간격)을 내보내고 렌더러가 그것을 토큰으로 풀기 때문에,
다크 모드 전환은 노드마다 속성을 고치는 일이 아니라 테마 변경 한 번입니다.

디자인 시스템은 이 저장소를 떠나 thisisthepy의 Compose 포크로 옮겨 갔고, 그곳에서 `org.thisisthepy.compose.*`
아래의 평범한 Compose 라이브러리가 되어 갑니다. 시스템마다 컴포넌트 라이브러리 하나
(`org.thisisthepy.compose.material3`, `.cupertino`, `.fluent`, `.liquidglass` 등), 그 위에서 기본으로
플랫폼 자신의 시스템을 따르는 `org.thisisthepy.compose.adaptive`, 그리고 두 층이 함께 쓰는 계약인
`org.thisisthepy.compose.designsystem`입니다.

---

## 🚀 시작하기

### 크레이트 쓰기

```bash
cargo add compose-rust@0.0.12
```

이 README의 프로그램은 0.0.12 다음 버전에 맞춰 쓰여 있습니다. 그 버전에서는 모든 위젯이 함수와
호출 매크로(`Column!(..)`)입니다. 0.0.12로는 그대로 빌드되지 않습니다. 그 버전이 나오기 전까지는
`develop` 브랜치에서 크레이트를 가져옵니다.

```toml
compose-rust = { git = "https://github.com/DarkPyonix/compose-rust", branch = "develop" }
```

`cargo build`가 대상에 필요한 렌더러를 알아내고, 크레이트 버전의 릴리스 아티팩트를 내려받아 함께
게시된 `.sha256`으로 확인한 뒤, `target/` 바깥의 캐시에 풀고 링크합니다. 설정할 환경 변수도, 실행할
스크립트도 없습니다.

맞아야 하는 것은 버전 번호가 아니라 크레이트가 생성된 스키마입니다. 모든 렌더러 아티팩트는 자기가
어느 스키마로 빌드됐는지 적고 있고, 크레이트는 자기 스키마를 압니다. 릴리스 뒤의 git 리비전은 그
릴리스의 버전을 그대로 둔 채 스키마가 바뀌므로, 릴리스의 렌더러가 다른 스키마로 빌드됐으면 빌드는
`develop`이 크레이트의 스키마로 게시한 렌더러를 `renderer-dev` 릴리스에서 대신 받습니다. 둘 다 맞지
않으면 빌드가 멈추고 크레이트의 스키마 해시, 각 렌더러의 해시, 시도한 두 주소를 알려 줍니다.

캐시는 스키마 해시와 대상으로 구분되므로 `cargo clean` 뒤에도 남고, 프로젝트끼리 공유되며, 스키마가
같은 크레이트 버전끼리도 공유됩니다. 한 버전의 두 리비전이 스키마가 다르면 같은 항목을 쓰지 않습니다.

아티팩트가 정적 아카이브인 곳(0.0.2부터 macOS와 Linux)에서 `cargo build`가 내는 것은 **실행
파일 하나**입니다. 렌더러, Compose, Skia, ICU가 그 안에 있고, 옆에 놓이는 것은 없으며, 불러오는 것은
시스템 라이브러리뿐입니다(macOS는 프레임워크와 `/usr/lib`, Linux는 libc, X11, GL, fontconfig,
FreeType). 어디로 복사해도 실행됩니다. Windows는 정적 렌더러가 게시될 때까지 GraalVM 네이티브
이미지, 즉 동반 파일을 옆에 둔 DLL을 내려받습니다([#24](https://github.com/DarkPyonix/compose-rust/issues/24)).
체크아웃에서 빌드하면 Windows Kotlin/Native 렌더러는 이미 실행 파일 하나입니다.

| 변수 | 효과 |
|---|---|
| `COMPOSE_RUST_RENDERER_DIR` | 이 디렉터리의 렌더러를 씁니다. 풀어 둔 아티팩트나 렌더러 빌드가 쓴 디렉터리이고, 정적 아카이브든 공유 라이브러리든 들어 있는 쪽을 링크합니다. 가장 먼저 확인하고, 설정되어 있으면 아무것도 내려받지 않으므로 직접 빌드한 렌더러, 벤더링한 사본, 오프라인 빌드가 모두 이것으로 됩니다 |
| `COMPOSE_RUST_CACHE_DIR` | 캐시 위치를 `$HOME/.cache/compose-rust`(Windows는 `%LOCALAPPDATA%\compose-rust`)에서 옮깁니다 |
| `COMPOSE_RUST_RENDERER_URL` | `https://github.com/DarkPyonix/compose-rust/releases` 대신 이 주소에서 내려받습니다. 미러나 GitHub에 닿지 않는 CI 기계를 위한 것입니다. 두 렌더러 모두 그 아래에서 같은 경로(`download/v<version>/...`, `download/renderer-dev/...`)로 찾습니다 |

`default-features = false`로 빌드하면 렌더러 없이 빌드되며, 헤드리스나 문서용 빌드에 씁니다. 그렇게
빌드한 바이너리는 창 없이 조용히 끝나지 않고, 무엇이 빠졌는지 알린 뒤 0이 아닌 값으로 종료합니다.

### macOS 애플리케이션 배포하기

`scripts/packager-macos/package-macos`는 `cargo build --release`가 만든 실행 파일을 애플리케이션
번들로 만듭니다. 이름, 식별자, 버전은 `dx` 번들 설정과 `Cargo.toml`에 이미 적힌 것을 씁니다.
Python 3.11과 Xcode 명령줄 도구가 필요하고, Apple 개발자 계정은 필요하지 않습니다.

```sh
scripts/packager-macos/package-macos app --manifest-dir . \
    --executable target/release/my-app --out dist
scripts/packager-macos/package-macos dmg --app "dist/My App.app" --out dist/MyApp-1.0.0.dmg
```

실행 파일은 애플리케이션이 도는 가장 낮은 macOS에 맞춰 빌드합니다. `Dioxus.toml`에 따로 적지
않았다면 13.0입니다. rustc의 기본값은 11.0이고, 거기에 맞춰 링크한 프로그램은 도는 내내 상수
데이터를 메모리에 둡니다(한 애플리케이션에서 5.9 MiB). crate가 애플리케이션 대신 정할 수 없으므로
애플리케이션의 `.cargo/config.toml`에 적습니다.

```toml
[env]
MACOSX_DEPLOYMENT_TARGET = "13.0"
```

이 설정 없이 빌드한 실행 파일에는 `package-macos`가 경고합니다.

번들에는 갱신 설정이 없습니다. 직접 배포는 Velopack으로 패키징하고 갱신합니다.

모든 번들은 임시(ad hoc) 서명됩니다. Apple 실리콘은 서명 없는 코드를 실행하지 않고, 임시
서명에는 계정이 필요 없습니다. 다만 Apple이 확인한 개발자를 가리키지 않으므로, **내려받은
사본을 처음 열 때 macOS가 확인을 요구합니다**.

- **macOS 15(Sequoia) 이상:** 앱을 열고, macOS가 확인할 수 없다고 하면 완료를 누릅니다.
  그다음 시스템 설정 > 개인정보 보호 및 보안에서 보안 항목까지 내려가 앱 옆의
  **그래도 열기**를 누르고(버튼은 약 한 시간 동안 남습니다), 다시 확인한 뒤 암호를 입력합니다.
- **macOS 14 이하:** 앱을 Control-클릭하고 **열기**를 고른 뒤 다시 **열기**를 누릅니다.
- **모든 버전:** `xattr -dr com.apple.quarantine "/Applications/My App.app"`은 다운로드
  표시를 지우고, 그러면 macOS가 묻지 않고 엽니다.

처음 실행하기 전에 앱을 응용 프로그램 폴더로 옮기십시오. 디스크 이미지나 다운로드 폴더에서
실행하면 macOS가 숨겨진 임시 사본을 실행합니다. 디스크 이미지에는 이 절차가
`If macOS will not open the app.txt`로 들어 있습니다.

### `develop`의 작성 API 쓰기

0.0.2에는 작성 API와 같은 스키마로 빌드한 렌더러가 들어 있으므로, 0.0.2에 의존하는 프로젝트는
따로 준비할 것 없이 화면을 씁니다. 렌더러는 릴리스와 함께만 게시되고, 빌드는 스키마가 다른 렌더러를
거부합니다. 그래서 0.0.2 이후 `develop`에 있는 것을 쓰려면 체크아웃에서 렌더러를 빌드한 뒤(아래)
샘플을 실행합니다. 체크아웃 안에서는 빌드가 내려받을 수 있는 무엇보다 그 렌더러를 먼저 링크합니다.

```bash
cargo run -p sample-minimal
```

체크아웃 바깥의 프로젝트는 `compose-rust`에 경로로 의존하고, `COMPOSE_RUST_RENDERER_DIR`로
렌더러를 가리킵니다(`$HOME/src/compose-rust/renderer/build/macos` 같은 절대 경로).

### 샘플

[`samples/`](https://github.com/DarkPyonix/compose-rust/tree/main/samples) 아래 애플리케이션 열한 개는
각각 실제 앱을 본떠 만들었고, 작성 API로 쓰였습니다.

| 샘플 | 다루는 것 |
|---|---|
| [`calculator`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/calculator) | 빽빽한 버튼 격자, 메모리 레지스터, 키 옆이나 시트에 놓이는 기록 |
| [`notepad`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/notepad) | 여러 줄 편집, IME, 파일 대화상자로 여는 파일, 앱 저장소에 남는 세션 |
| [`todo`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/todo) | 안정된 키, 목적지로 쓰는 필터, 수천 행을 다루는 `LazyColumn` |
| [`chat`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/chat) | Enter로 보내고 Shift+Enter로 줄을 바꾸는 입력, 워커 스레드에서 흘러 들어오는 답 |
| [`minimal`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/minimal) | 흑백 구성 요소 시트: 스테퍼, 세그먼트 컨트롤, 카드, 스위치, 그라데이션, 그림자, `Canvas` 그림 |
| [`store`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/store) | 캐러셀, 분류 띠, 두 칸 격자, 합계를 내는 장바구니 |
| [`statistics`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/statistics) | `Canvas`로 그리고 역할로만 칠한 다이얼과 한 주의 비용 |
| [`selfcare`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/selfcare) | 기분 고르기, 그려 낸 얼굴, 칩 격자, 윈도잉되는 카드 행 |
| [`podcast`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/podcast) | `Canvas`로 그린 파형, 내비게이션 막대를 덮는 전체 화면 페이지 |
| [`academic`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/academic) | 과목 타일 격자, 열린 강의와 잠긴 강의 |
| [`social`](https://github.com/DarkPyonix/compose-rust/tree/main/samples/social) | 그림이 든 카드, 선반 셋, 내비게이션 막대를 덮는 강좌 페이지 |

앞의 넷은 적응형으로, 플랫폼의 디자인 시스템을 따릅니다. 나머지 일곱은 Cupertino로 통일되어
있습니다. [가이드의 샘플 표](https://darkpyonix.dev/compose-rust/ko/getting-started.html#samples)가
각 샘플을 그것이 보여 주는 절에 이어 줍니다.

### 이 저장소에서 작업하기

```bash
./scripts/setup-check.sh   # checks every tool the build needs and prints the fix for anything missing
./scripts/check.sh         # fmt, clippy, tests, quick benchmarks, Kotlin build and tests
```

워크스페이스는 Rust **1.85+**(edition 2024)를 대상으로 하며, `rustfmt`와 `clippy`가 필요합니다.
Kotlin은 따로 설치할 것이 없습니다. `renderer/kotlin`(Windows는 `kotlin.bat`)이 처음 쓸 때 고정된
툴체인을 내려받습니다.

**렌더러 빌드.** 렌더러는
[`thisisthepy/compose-multiplatform-core-extended`](https://github.com/thisisthepy/compose-multiplatform-core-extended)의
고정된 커밋을 씁니다. 게시된 빌드에 없는 것(Linux 타깃, 텍스트 선택 메뉴, 복사 키)을 더하고 데스크톱
창 코드를 가진 Compose 포크입니다. 먼저 포크를 `~/.m2`에 게시하고, 그다음 렌더러를 빌드합니다.
렌더러 스크립트는 Kotlin 툴체인이 돌기 전에 포크의 아티팩트를 확인하고, 빠진 것이 있으면 그것을
게시하는 명령을 알려 줍니다.

```bash
# macOS
./renderer/scripts/build-compose.sh --target macosArm64
./renderer/desktop/scripts/build-macos.sh --release                # build/macos/

# Linux (두 아키텍처의 Compose. arm64는 x64에서 교차 컴파일)
./renderer/scripts/build-compose.sh --target linux
./renderer/desktop/scripts/build-linux.sh --release                # build/linux/
./renderer/desktop/scripts/build-linux.sh --release --arch arm64   # build/linux-arm64/
```

각 렌더러 스크립트는 고정 커밋의 포크 창 모듈도 게시하고, Compose, Skia, 인터프리터가 들어간 정적 라이브러리 하나, `libcompose_rust_renderer.a`를
만듭니다. 릴리스가 내보내는 것과 같은 아카이브이고, 옆에 `schema-hash.txt`가 놓입니다. 체크아웃
안에서는 빌드가 내려받을 수 있는 무엇보다 이 워크스페이스 빌드를 먼저 링크하고, 그다음이
`renderer/build/native-image/dist/lib`의 네이티브 이미지입니다. `DXC_MACOS_NATIVE_LIB`과
`DXC_LINUX_NATIVE_LIB`은 여전히 정적 렌더러 디렉터리를 직접 가리키며 그 모두보다 앞섭니다.

CI는 `.github/scripts/package-static-renderer.sh`로 아카이브를 묶고
`.github/scripts/check-single-executable.sh`로 결과를 확인합니다. 릴리스가 담는 모양 그대로의
아티팩트로 애플리케이션을 빌드해 `otool -L`이나 `readelf -d`를 읽고, 실행 파일만 빈 디렉터리에
복사해 그리는지, 그리고 기계에 ICU 데이터 파일이 없는 상태에서 한국어를 바르게 배치하는지(모든
글리프를 찾고, 단어를 통째로 찾고, 줄을 단어 사이에서 나누는지) 봅니다.

Windows에서는 `renderer/desktop/scripts/build-windows.sh`가 Kotlin/Native 렌더러를 빌드하고,
`DXC_WINDOWS_NATIVE_LIB`가 그 출력(`renderer/build/windows`)을 가리키면 빌드가 그것을 링크합니다.
MSVC가 링크한 실행 파일 하나이고, 옆에 놓이는 것은 없습니다. 이 변수가 없으면 Windows는
`renderer/desktop/scripts/build-native-windows.ps1`로 빌드하는 GraalVM 네이티브 이미지를 쓰며, 이
스크립트는 bash 부분을 Git Bash로 돌립니다. Kotlin/Native 아카이브는 게시되면 내려받는 기본값이
됩니다([#24](https://github.com/DarkPyonix/compose-rust/issues/24)). 빌드가 실패하면
[문제 해결 페이지](https://darkpyonix.dev/compose-rust/ko/troubleshooting.html)가 포크의 아티팩트, 낡은
해석 상태, Windows에서 Git Bash의 `PATH` 문제를 다룹니다.

**JVM 개발 셸**은 렌더러 자체를 고칠 때 가장 빠른 루프이며, 핫 리로드와 `@Preview`가 됩니다. JVM은
여기서만 허용되고, 배포물에는 절대 들어가지 않습니다.

```bash
cd renderer && ./kotlin run -m desktop
```

---

## 🗂 저장소 구조

```
compose-rust/     the crate: boundary, protocol, schema, codegen, renderer download
renderer/         the Kotlin renderer: interpreter, generated shims, one module per platform
samples/          11 sample applications on the authoring API, and the frames library their tests record through
docs/             the user guide (docs/guide) and translations (docs/locales)
scripts/          setup check, quality gate, release and publishing scripts, script tests
.github/          CI workflows
```

dioxus-compose용 어댑터와 기준선은 [dioxus-compose](https://github.com/DarkPyonix/dioxus-compose)로 옮겨 갔습니다.
`samples/` 아래 샘플은 compose-rust 작성 API로 작성되어 있으며 워크스페이스와 함께 빌드됩니다. 디자인
시스템은 `extended/design-systems/` 아래로, 데스크톱 창 코드는 `extended/window/` 아래로 Compose 포크
[thisisthepy/compose-multiplatform-core-extended](https://github.com/thisisthepy/compose-multiplatform-core-extended)에
옮겨 갔습니다.

---

## 📚 문서

- **가이드:** [darkpyonix.dev/compose-rust](https://darkpyonix.dev/compose-rust/), 영어와 한국어.
- **저장소:** [github.com/DarkPyonix/compose-rust](https://github.com/DarkPyonix/compose-rust)

---

## 📄 라이선스

[Apache License 2.0](../../LICENSE).
