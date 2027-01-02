# SPEC

이 문서는 dioxus-compose의 요구사항과 수용 기준을 정의합니다. 근거는 [INTENT.md](INTENT.md)에 있습니다.

- 상태 표기: `Draft`(합의 전), `Agreed`(구현 가능), `Done`(수용 기준 통과)
- 요구사항 ID는 한 번 부여하면 재사용하지 않습니다. 폐기할 때는 `Withdrawn`으로 남깁니다.

## 1. 용어

| 용어 | 정의 |
|---|---|
| Host | Rust 프로세스. 사용자 UI 코드(compose-rust의 composable 함수, 또는 그 위에 얹힌 Dioxus 컴포넌트)와 도메인 로직을 소유합니다 |
| Composition | compose-rust 런타임이 슬롯 테이블에 들고 있는 composable 호출의 기록. 상태가 바뀌면 그 상태를 읽은 스코프만 다시 실행됩니다(FR-39) |
| Renderer | AOT 컴파일된 Kotlin/Compose 네이티브 라이브러리. 스키마 인터프리터를 포함합니다 |
| Schema | Renderer가 해석할 수 있는 위젯 타입, 속성, Modifier, 이벤트의 닫힌 집합 |
| Mutation | 노드 트리 변경 명령 한 단위 |
| Event | Renderer에서 Host로 올라오는 사용자 입력 알림 |
| Node ID | Host가 발급하는 노드 식별자. 해당 세션 안에서 고유합니다 |
| Handler ID | Host가 발급하는 이벤트 핸들러 식별자 |

## 2. 아키텍처

```
┌──────────────── Host (Rust) ────────────────┐
│ 사용자 composable (compose-rust API)          │
│   또는 dioxus-compose: rsx!, hooks, VirtualDom │
│ compose-rust recomposition 런타임 (슬롯 테이블) │
│ 노드 트리 → Mutation 레코드 → 배치 버퍼          │
└───────────────────┬─────────────────────────┘
                    │  동기 직접 호출 (UI 스레드) + 배치 버퍼
┌───────────────────┴──── Renderer (Kotlin) ───┐
│ 코드젠 심 (@CEntryPoint / @CName / JNI / wasm) │
│ 프로토콜 디코더 → Node 테이블 (snapshot state)  │
│ 스키마 인터프리터 @Composable RenderNode       │
│ 렌더러 소유 창 + Compose 장면 (AWT 없음)       │
│   / Compose iOS(UIKit)                       │
└──────────────────────────────────────────────┘
```

## 3. 기능 요구사항

### FR-1 노드 트리 구성 (`Done`)
Host는 Mutation 시퀀스로 Renderer의 노드 트리를 생성, 수정, 삭제, 이동할 수 있어야 합니다.
- Host는 부모마다 그 아래에 선 것들을 **순서대로** 들고 있습니다. 그 목록에는 Renderer가 그린 노드, Dioxus 플레이스홀더, 그리고 템플릿의 동적 자식이 채워지기 전까지 서 있는 표식이 함께 들어갑니다. 인덱스에 세는 것은 그린 노드뿐입니다.
- 빈 분기(`if false`)와 빈 반복은 Dioxus 플레이스홀더를 남깁니다. 플레이스홀더는 Compose 트리의 노드가 아니라서 node id 0을 싣고, Host는 그 자리에 `Insert`를 보내지 않습니다. 대신 목록에서 자기 자리를 지키고, 그 분기가 채워질 때 보내는 `Insert`가 그 자리를 싣습니다. 플레이스홀더는 모두 node id가 같으므로 node id로 구분하면 서로의 자리를 덮어씁니다. **엘리먼트별로** 구분합니다.
- 자리는 기억해 두지 않고 매번 목록에서 읽습니다. 형제 하나가 사라지면 그 뒤가 모두 앞으로 당겨지므로, `Insert`를 보낼 때 적어 둔 인덱스는 다음 삭제까지만 참입니다. 열려 있을 때만 항목을 선언하는 `Menu`가 여기에 걸렸습니다. 항목 넷이 사라질 때 Dioxus가 마지막 항목을 플레이스홀더로 바꾸고, 플레이스홀더가 그 항목의 적어 둔 인덱스(넷)를 물려받아, 다시 열었을 때 항목들이 앵커 하나뿐인 목록의 끝 너머인 4번부터 들어갔습니다.
- `Insert`/`Move`가 싣는 인덱스는 **그 레코드를 적용하는 순간의** 자식 목록에서의 자리입니다. 완성된 트리에서의 자리가 아닙니다. Dioxus가 뒤쪽 동적 자식을 먼저 만들 때 둘이 갈라집니다. `Menu`의 항목들은 앵커보다 먼저 만들어지므로 항목이 0, 1번으로 들어가고 그 다음 앵커가 0번으로 들어가서 항목들을 뒤로 밉니다. Renderer는 배치를 순서대로 적용하고, 목록 끝을 넘는 인덱스는 끝으로 줄입니다.
- 자기 자신이나 자기 자손 아래로 넣는 `Insert`/`Move`는 부모 사슬에 뿌리가 없게 만듭니다. Renderer는 붙이기 전에 그런 `Insert`를 거부하고 `ProtocolError`로 알리며 가지고 있던 트리를 그대로 둡니다(NFR-7).
- 수용 기준: `Create`, `SetProp`, `SetModifier`, `Insert`, `Move`, `Remove`로 임의의 트리를 만들 수 있고, 적용 결과가 Renderer의 트리 덤프와 일치합니다.
- 수용 기준: 부모가 다른 빈 분기 둘이 동시에 채워질 때 각 분기의 내용이 자기 부모 아래에 붙고, Host가 보내는 부모 사슬은 순환하지 않습니다. 순환하는 `Insert`를 받은 Renderer는 프로세스를 중단하지 않고 `ProtocolError`를 보냅니다. **(2026-09-21 통과)**
- 수용 기준: 리스트 아이템 안의 `Menu`가 열려 있을 때만 항목을 선언해도, 항목들은 앵커 다음 자리부터 자기 메뉴 아래에 붙습니다. 메뉴를 열고 닫기를 되풀이하고 리스트의 윈도가 그 위를 오간 뒤에도 같습니다. **(2026-09-22 통과)**
- 수용 기준: 앵커보다 먼저 도착한 `Menu`의 항목들이 배치를 순서대로 적용한 Renderer의 트리에서 앵커 뒤에 섭니다. **(2026-09-22 통과)**

### FR-2 스키마 기반 렌더링 (`Done`)
Renderer는 스키마에 정의된 위젯 타입만 해석해서 해당 Compose 컴포저블로 렌더링합니다.
- 최소 스키마(M0): `Column`, `Row`, `Box`, `Text`, `TextField`, `Button`, `Spacer`, `LazyColumn`(FR-8)
- 디자인 확장: `ScrollColumn`. 값 모델은 FR-13, 테마는 FR-14를 따릅니다
- 수용 기준: 스키마에 없는 타입이나 속성을 받으면 크래시하지 않고 `ProtocolError` 이벤트를 보냅니다.

### FR-3 이벤트 전달 (`Done`)
사용자 입력은 `(node_id, handler_id, payload)` 형태로 Host 핸들러를 **동기로 직접 호출**합니다(PR-1). 핸들러는 반환값을 돌려줄 수 있습니다. 클로저는 경계를 넘지 않습니다.
- 수용 기준: Button 클릭이 등록된 Rust 핸들러를 정확히 한 번 호출합니다.

### FR-4 상태 갱신 반영 (`Done`)
Host 상태가 변경되면 변경분만 전송하고, Renderer는 해당 노드만 recomposition합니다.
- 수용 기준: Text 하나의 내용을 바꿀 때 전송되는 Mutation은 `SetProp` 1건입니다. 형제 노드는 recomposition되지 않습니다(recomposition 카운터로 확인).
- 수용 기준: 노드 하나가 생기거나 없어지면 그 부모만 다시 구성됩니다. 부모의 형제와 그 자식은 recomposition되지 않습니다(`fr4_a_node_that_comes_or_goes_recomposes_only_its_parent`) `[leader 승인] (darkpyonix leader, 2027-01-02, #1458)`.

### FR-5 비제어 TextField (`Agreed`)
- TextField의 편집 값과 조합 상태는 Renderer가 소유합니다.
- Renderer는 변경을 알림 이벤트(`TextChanged`, 디바운스 적용)와 확정 이벤트(`TextSubmitted`, `FocusLost`)로 보냅니다.
- Host가 값을 바꿀 때는 명시적 명령 `SetText(node_id, text, selection)`을 씁니다. Renderer는 IME 조합이 진행 중이면 조합이 끝날 때까지 적용을 미룹니다.
- 수용 기준: §6 IME 체크리스트를 통과합니다. **핵심 5개 항목은 2026-09-21 native-image 빌드에서 확인했습니다.** 나머지 4개(멀티라인 Enter 처리, 한글 혼합 붙여넣기, 일본어/중국어 후보창 위치, TextChanged 중 조합 유지)는 미확인이므로 `Done`이 아닙니다.
- 읽기 전용(`read_only`, `PropertyKind::ReadOnly = 215`, Bool) `[leader, provisional, 2026-11-20]`: `read_only(true)`인 `TextField`는 포커스, 캐럿 이동, 텍스트 선택과 복사를 유지하되 타이핑·삭제·붙여넣기 등 편집을 적용하지 않으며, 접근성 트리에 읽기 전용으로 노출됩니다. 수용 기준: `read_only(true)`인 필드에서 타이핑해도 값이 바뀌지 않고 `TextChanged`가 발생하지 않으며, 캐럿·선택·복사와 읽기 전용 접근성 상태가 동작합니다(Rust + 데스크톱 렌더러 테스트).
- 작성 API에서의 `SetText` `[leader, 2026-11-25, 이슈 #1075]`: 조합(composition) 코드는 노드 id를 보지 못하므로 `FocusHandle`과 같은 모양의 `TextFieldHandle`(`use_text_field_handle()`, `TextField`의 `text_handle`)로 필드에 묶고, `set_text`로 값을 바꿉니다. 필드는 여전히 비제어이고(D5), 나중에 바뀐 `text` 인자는 살아 있는 필드를 바꾸지 않습니다. 수용 기준: 화면에 있는 필드에 대해 `set_text`를 부르면 다음 배치에 그 노드의 `SetText`가 1건 실리고 새 노드는 만들어지지 않습니다. 빈 문자열도 값으로 보냅니다. 배치 전에 여러 번 부르면 마지막 값 하나만 보냅니다. 화면에 없는 핸들은 아무것도 보내지 않습니다(Rust 테스트 `fr5_text_field_handle_*`).

### FR-5.1 TextField의 입력 모드: 가림과 숫자 (`Draft`, 이슈 #1165, [leader, 2026-12-11])
비밀번호, 토큰, PIN을 받는 칸은 글자가 화면에 보이고 복사되면 안 됩니다. 숫자만 받는 칸(포트, 개수, 금액)은 다른 글자를 받으면 안 됩니다. Compose의 안정 API(`PasswordVisualTransformation`, `KeyboardOptions(keyboardType = ...)`)로 렌더러에서 합니다.
- `TextField`에 두 속성을 더합니다. 스키마는 Rust(`schema.rs`)에 정의하고 Kotlin은 codegen이 만듭니다.
  - `obscured`(`PropertyKind::TextFieldObscured = 255`, Bool, 기본 false): 값을 가린 글자(플랫폼 관례의 점)로 그립니다.
  - `input_kind`(`PropertyKind::TextFieldInputKind = 256`, u8 열거형 `TextInputKind`: 0 `Text`, 1 `Number`, 2 `Decimal`, 3 `Phone`, 4 `Email`, 5 `Uri`, 기본 `Text`). 알 수 없는 값은 `Text`로 다룹니다. `Phone`, `Email`, `Uri`는 소프트 키보드만 고르고 글자를 거르지 않습니다.
- 작성 API: `TextField(..).obscured(bool)`, `.input_kind(TextInputKind)`(`TextField!`의 `obscured`, `input_kind`). 부르지 않으면 속성을 보내지 않고 지금과 같습니다.
- **가림 모드.**
  - 값은 Renderer가 가집니다(FR-5, D5). 가림은 그리기만 바꾸고 `TextChanged`, `TextSubmitted`로 Host에 가는 값은 원문입니다.
  - 잘라내기와 복사는 단축키, 우클릭 메뉴(FR-33.1), 텍스트 도구 막대 어디서도 동작하지 않고 메뉴에서 비활성으로 보입니다. 붙여넣기와 전체 선택은 됩니다.
  - 접근성은 그 칸을 비밀번호 칸으로 알립니다(macOS AX secure text field, Windows UIA IsPassword, AT-SPI password text, Android/iOS의 password 의미). 화면 읽기 프로그램은 값을 읽지 않습니다.
  - 가림 칸에 포커스가 있는 동안 IME 조합을 쓰지 않습니다(플랫폼이 허용하는 곳에서 ASCII 입력 소스). macOS는 포커스 동안 보안 입력(`EnableSecureEventInput`)을 켜고 포커스를 잃으면 끕니다. 창 쪽 변경은 포크가 합니다(19.8).
  - Renderer는 가림 칸의 값을 로그에 남기지 않습니다.
  - `multiline`과 함께 오면 가림이 이기고 한 줄로 그립니다.
  - 실행 중에 바꾸어도 노드를 다시 만들지 않고, 값과 캐럿은 유지됩니다.
- **숫자 모드.**
  - `Number`: 숫자(0-9)와 맨 앞의 `-` 하나만 받습니다. `Decimal`: 그에 더해 소수점 하나를 받습니다. 소수점 글자는 시스템 로캘을 따릅니다.
  - 받지 않는 글자는 입력, 붙여넣기, IME 확정 어느 길로 와도 값에 들어가지 않고 `TextChanged`도 생기지 않습니다. 붙여넣은 글자 중 받는 글자만 남깁니다. 조합 중인 글자는 거르지 않고, 확정될 때 거릅니다(조합 중에 거르면 IME가 깨지기 때문입니다).
  - 모바일은 숫자 키보드(`KeyboardType.Number`, `Decimal`)를 띄웁니다.
  - 값은 여전히 문자열입니다. 숫자로 바꾸는 일은 Host가 합니다.
- Host의 `SetText`도 같은 규칙을 따릅니다. 숫자 모드에 받지 않는 글자가 든 `SetText`는 받는 글자만 남겨 적용합니다.

수용 기준.
1. `obscured(true)` 칸에 "abc"를 치면 화면에는 가린 글자 세 개가 그려지고 `TextChanged`는 "abc"를 싣습니다(`fr5_1_obscured_field_draws_masked_and_reports_plain`).
2. 가림 칸에서 Command/Control C, X와 우클릭 메뉴의 복사, 잘라내기가 클립보드를 바꾸지 않고, 메뉴에서 두 항목이 비활성입니다(`fr5_1_obscured_field_disables_copy_and_cut`).
3. 가림 칸의 의미 정보에 password가 있습니다(`fr5_1_obscured_field_is_password_to_accessibility`). 실제 VoiceOver, Narrator, Orca가 비밀번호 칸으로 읽고 값을 읽지 않는 것은 §7의 방식으로 손으로 확인합니다.
4. macOS에서 가림 칸에 포커스가 있는 동안 보안 입력이 켜지고 포커스를 잃으면 꺼집니다(포크의 시험). 한글 IME 조합이 가림 칸에서 시작되지 않는 것은 §6처럼 native 빌드에서 손으로 확인합니다.
5. `Number` 칸에 "12a3"을 치거나 붙여넣으면 값이 "123"이고, "a"에 대해 `TextChanged`가 없습니다(`fr5_1_number_field_rejects_non_digits`). `Decimal`은 "1.2.3"에서 "1.23"이 됩니다.
6. `Number` 칸에 `SetText("4x2")`가 오면 값이 "42"입니다(`fr5_1_number_field_filters_set_text`).
7. 속성을 주지 않은 `TextField`는 프로토콜 벡터와 화면이 지금과 같습니다(`fr5_1_default_text_field_unchanged`).

#### FR-5.2 입력란이 아닌 노드의 IME 조합 (`Draft`, 이슈 #1155) `[leader, 2026-12-11]`
- 터미널, 직접 그리는 코드 편집기, 캔버스 위 글자 도구처럼 `TextField`가 아닌 노드도 한글, 일본어, 중국어 조합을 받아야 합니다. 키 이벤트(FR-45)만으로는 조합이 되지 않기 때문입니다.
- 포커스를 받을 수 있는 노드(`Box`, `Column`, `Row`, `AbsoluteBox`)에 핸들러 속성 `OnTextInput`(`PropertyKind` 274)을 둡니다. 이 속성이 있으면 노드는 포커스 대상이 되고, 포커스를 가진 동안 Renderer가 Compose의 `PlatformTextInputModifierNode`와 `establishTextInputSession`으로 OS 입력기 세션을 엽니다. 포커스를 잃으면 세션을 닫습니다. macOS, Windows, Linux, Android, iOS, 웹 모두에서 엽니다. Ember의 화면은 모든 OS에서 같고, 휴대폰에서도 터미널을 쓰기 때문입니다. HTML 페이지의 상자는 `AbsoluteBox`(FR-42)로 그려지므로 함께 넣습니다. 이 네 위젯이 아닌 위젯에 `OnTextInput`이나 `TextInputCaret`을 쓰면 Renderer는 `UNSUPPORTED_PROPERTY`로 알리고 무시합니다. 스키마는 Rust에 정의하고 Kotlin은 codegen이 만듭니다.
- **조합 상태는 Renderer가 가집니다(D5).** Host는 알림만 받고 조합 글자를 Renderer로 돌려보내지 않습니다.
- Host 이벤트 `TextInput { phase, text }`(이벤트 태그 89, `EventPayloadType` 50)로 알립니다. `phase`는 0 조합 시작, 1 조합 갱신(지금 조합 중인 글자), 2 조합 끝(확정된 글자, 취소면 빈 글자), 3 조합 없이 바로 확정된 글자(영문 등)입니다. 3보다 큰 `phase`나 길이가 맞지 않는 레코드는 `ProtocolError`입니다. 지우기, 커서 이동 같은 편집 명령은 지금처럼 키 이벤트(FR-45)로 옵니다.
- 후보 창의 위치: 노드는 속성 `TextInputCaret`(`PropertyKind` 275, 노드 안 dp 좌표의 `x, y, w, h`)로 캐럿 자리를 알립니다. Renderer는 그것을 루트 좌표로 옮겨 세션의 캐럿 사각형으로 넘기고, 없으면 노드의 사각형을 씁니다.
- 조합 중에는 키가 Host로 가지 않습니다. 조합에 먹힌 키가 두 번 처리되지 않게 하기 위해서입니다. 조합을 시작하는 첫 키는 조합 전이므로 `KeyDown`으로 먼저 Host에 갑니다.
- Host가 `OnKeyDown`으로 소비한 키는 입력기의 다음 호출(조합 시작, 확정, 바로 확정된 글자)을 막습니다. 글자를 만들지 않는 키(화살표, 수정키와 함께 누른 단축키)는 막지 않습니다. 그래서 터미널처럼 글자를 `OnTextInput`으로 받는 노드는 글자를 내는 키를 소비하지 않아야 합니다. 소비하면 그 키로는 조합이 시작되지 않습니다.
- 조합이 열린 채 포커스를 잃거나, `OnTextInput`이 지워지거나, 노드가 지워지면 Renderer는 그때까지의 글자로 phase 2를 한 번 보내고 조합을 닫습니다. Host가 끝나지 않은 조합을 들고 있지 않게 하기 위해서입니다.
- 수용 기준:
  1. `OnTextInput`을 가진 노드에 포커스를 주면 입력기 세션이 열리고, 포커스를 잃으면 닫힙니다(`fr5_2_non_field_node_opens_input_session`).
  2. 가짜 입력기로 "ㅎ", "하", "한"을 조합하고 확정하면 Host가 phase 0, phase 1 셋, phase 2 "한"을 이 순서로 받습니다(`fr5_2_composition_events_in_order`).
  3. 조합 중에 Host가 트리를 바꾸는 재구성이 와도 조합이 끊기지 않습니다(`fr5_2_composition_survives_recomposition`).
  4. 조합에 쓰인 키는 `KeyDown`으로 Host에 가지 않습니다(`fr5_2_composed_keys_not_reported`).
  5. `TextInputCaret`이 세션의 캐럿 사각형으로 넘어갑니다(`fr5_2_caret_rect_reaches_session`).
  6. macOS, Windows, Linux의 native 빌드, Android 기기, iOS 시뮬레이터, 웹 브라우저에서 한글, 일본어, 중국어 입력기로 조합하고 후보 창이 캐럿 옆에 뜨는 것을 §6의 방식으로 손으로 확인합니다. 캐럿 사각형이 어느 OS의 후보 창에 닿지 않으면 포크가 먼저 고칩니다.
  7. 속성이 없는 노드는 동작이 지금과 같고, 기존 프로토콜 벡터의 바이트도 같습니다. 새 속성과 이벤트 종류가 스키마에 들어가므로 `schema-hash.txt`는 바뀝니다.
  8. 포커스를 잃거나 `OnTextInput`이나 노드가 지워질 때 열린 조합이 phase 2로 한 번 끝납니다(`fr5_2_removing_on_text_input_ends_the_composition`).
  9. Host가 소비한 글자 키는 조합을 시작하지 않고, 소비한 화살표 키는 입력기의 확정 글자를 막지 않습니다(`fr5_2_consumed_key_does_not_start_a_composition`, `fr5_2_consumed_arrow_keeps_input_method_text`).
  10. `Box`, `Column`, `Row`, `AbsoluteBox`가 아닌 위젯의 `OnTextInput`은 `UNSUPPORTED_PROPERTY`입니다(`fr5_2_on_text_input_is_only_for_containers_that_take_focus`).
  11. 조합이 없을 때 입력기가 보내는 지우기(예: iOS 화면 키보드의 지우기)는 `Backspace`나 `Delete` 키 이벤트로 Host에 갑니다(`fr5_2_input_method_deletion_comes_as_a_key`).
  12. 포커스 요청을 받은 `AbsoluteBox`가 입력기 세션을 열고 키를 받습니다. `OnTextInput` 없이 키 핸들러만 있어도 포커스와 키를 받습니다(`fr5_2_absolute_box_takes_the_focus_and_text_input`, `fr5_2_absolute_box_with_a_key_handler_takes_a_focus_request`).

### FR-6 Dioxus 렌더러 (`Done`)
`dioxus-core` VirtualDom의 `Mutations`를 프로토콜 Mutation으로 변환하는 렌더러를 제공합니다.
- **2026-10-03부터 이 렌더러는 compose-rust 위에 얹히는 층입니다(INTENT D2).** compose-rust의 작성 API는 FR-39이고, Dioxus 층은 그것과 같은 노드 트리와 같은 와이어로 내려갑니다. 이 요구사항의 수용 기준은 그대로 유효합니다.
- 사용자 코드는 `rsx!`와 훅만으로 작성하고, 프로토콜을 직접 다루지 않습니다.
- 수용 기준: M0 화면을 `rsx!` 컴포넌트로 재작성했을 때 동일하게 동작합니다.

### FR-7 스키마 코드젠 (`Done`)
위젯, 속성, Modifier, 이벤트 페이로드는 Rust에서 단일 소스로 정의하고 Kotlin 타입과 코덱을 생성합니다.
- 양쪽 모두 exhaustive match가 적용됩니다(Rust `enum`은 Kotlin `sealed interface`로 생성).
- 핸드셰이크 때 스키마 해시를 비교해서 불일치하면 초기화를 실패시킵니다.
- 수용 기준: Rust 스키마에 속성을 추가하고 Kotlin 인터프리터를 갱신하지 않으면 **빌드가 실패**합니다.
- codegen은 **자기가 컴파일된 크레이트 디렉터리에만 씁니다.** cargo가 실행 시점에 알려 준 크레이트 디렉터리가 그것과 다르면 파일을 하나도 만들지 않고 두 경로를 찍으며 0이 아닌 코드로 끝납니다. 규격과 근거는 §5.4.
- 수용 기준: `CARGO_MANIFEST_DIR`을 다른 디렉터리로 두고 codegen 바이너리를 실행하면 그 디렉터리는 비어 있는 채로 남고, 종료 코드가 0이 아니며, 메시지에 컴파일된 경로와 실행된 경로가 모두 나옵니다.

근거(2026-09-22):
- `generated_protocol.rs`의 `fr7_generated_kotlin_matches_schema`가 체크인된 `Protocol.gen.kt`를 생성기 출력과 바이트 단위로 비교합니다. 스키마를 고치고 코드젠을 돌리지 않으면 여기서 빨개집니다. 프로토콜 벡터도 같은 방식으로 `fr7_generated_vectors_match_schema`가 붙잡습니다.
- `interpreter_exhaustiveness.rs`가 두 번째 고리를 봅니다. 생성기가 내놓는 `WidgetKind`, `PropertyKind`, `Modifier`, `Mutation`의 모든 변형이 인터프리터의 해당 `when`에 이름으로 나와 있어야 합니다. Kotlin의 exhaustive `when`이 원래 하던 일이지만 `else` 한 줄이면 사라지므로, `else`로 바꿔도 빨개지도록 Rust 테스트가 대신 확인합니다. iOS가 같은 파일을 심링크로 쓰는지도 같은 파일이 봅니다.
- 실제로 확인했습니다: `PropertyKind`에 변형을 하나 더하고 인터프리터를 그대로 두면 `fr7_every_property_in_the_schema_has_an_arm_in_the_interpreter`가 실패하고, `PropertyKind.Progress` 팔을 `else -> false`로 바꿔도 같은 테스트가 실패합니다.
- 체크아웃 경계: `codegen_tree.rs`가 codegen 바이너리를 다른 `CARGO_MANIFEST_DIR`로 실행해서 그 디렉터리가 비어 있는 채로 남는지, 종료 코드와 메시지가 두 경로를 말하는지 확인합니다.
- 스키마 해시: `boundary_hardening.rs`(지금 dioxus-compose에 있음)의 `nfr7_init_with_a_wrong_schema_hash_returns_a_status`가 불일치 핸드셰이크에서 `init`이 실패 상태를 돌려주는지 보고, iOS 쪽은 `ProtocolBufferTest.pr4_handshake_carries_the_schema_hash_the_host_checks`가 Host가 검사하는 그 해시를 핸드셰이크에 싣는지 봅니다.

### FR-8 LazyColumn 윈도잉 (`Done`)
- Host는 아이템 총 개수와 안정적인 key를 알립니다.
- Renderer는 보이는 범위를 `RangeRequested`로 요청하고, Host는 요청받은 구간과, 초점을 가진 아이템 하나만 생성합니다. 그 밖으로 구간을 넓히지 않습니다. 아이템의 순서가 바뀌면 구간의 개수는 그대로 두고 시작만 옮깁니다(아래 '자리 지킴').
- **선읽기 버퍼는 Renderer가 소유합니다.** Renderer가 가시 범위에 버퍼를 더한 값을 `start`, `count`로 보냅니다. 스크롤 위치가 Renderer에 있으므로(D5) 얼마나 미리 읽을지 아는 쪽도 Renderer입니다. Host가 따로 버퍼를 더하면 Renderer는 받은 서브트리가 전체 목록의 몇 번째 자리에 놓이는지 알 수 없습니다. 아이템의 전역 인덱스는 Host가 아이템마다 `item_index`로 알립니다.
- 아이템 식별: Host가 아이템마다 `Box` 래퍼 노드를 만들고 `item_key`(문자열)를 실어 보냅니다. Renderer는 그 값을 Compose `LazyColumn`의 key로 씁니다.
- Renderer는 `item_count`개짜리 실제 Compose `LazyColumn`을 그립니다. 각 아이템을 `item_index`의 자리에 그리고, 아이템이 없는 자리는 비워 둡니다. 그래서 스크롤 막대와 스크롤 거리가 전체 목록 기준으로 맞습니다.
- 와이어: `RangeRequested`는 이벤트 태그 7(32바이트, `start: u32`, `count: u32`, `first_visible: u32`, `focused: u32`)입니다. `first_visible`은 처음 보이는 아이템의 전역 인덱스입니다. `focused`는 키보드 초점이 안에 있는 아이템의 전역 인덱스이고, 없으면 `0xFFFFFFFF`입니다. 네 값은 모두 Renderer가 마지막으로 받은 배치의 순서로 셉니다. Host는 `item_count`, `item_key`, `item_index`(속성 282, 정수), `on_range_requested` 속성으로 선언합니다.
- **목록은 뷰포트입니다.** Host가 높이를 정해주지 않았다면(`height`, `size`, `fill_max_height`, 그리고 세로로 쌓는 부모 아래의 `weight`) Renderer는 목록에 주어진 높이를 채웁니다. 자기 아이템 높이로 줄어든 목록은 다시 커질 수 없습니다. 요청하는 구간이 지금 높이로 결정되기 때문입니다. `Row` 아래의 `weight`는 너비의 몫이므로 높이를 정하지 않습니다(13.4).
- **크기가 0인 아이템은 목록의 끝이 아니라 빈 자리입니다.** 보이는 자리는 실제로 자리를 차지하는 것만 셉니다. 화면에 있는 윈도우가 아무것도 그리지 않으면 그 윈도우를 그대로 둡니다. 그러지 않으면 크기 0 아이템이 모두 보이는 것으로 보고되어 컬렉션 전체 크기의 구간을 요청하고, 두 윈도우가 프레임마다 서로를 대체하면서 아무것도 그려지지 않습니다.
- **자리 지킴 (이슈 #1395, [leader 승인], 2026-12-28).** key가 있는 아이템이 처음 보이는 아이템 앞에 더해지거나 빠져도, 처음 보이던 아이템과 그 오프셋은 그대로입니다. Host는 마지막으로 보낸 아이템의 key를 기억했다가, 처음 보이던 아이템이 새 순서에서 몇 번째인지 찾아 그만큼 구간을 옮긴 배치를 보냅니다. Renderer는 같은 배치에서 스크롤 위치를 그 자리로 옮기므로 빈 자리가 보이는 프레임이 없습니다. 처음 보이던 아이템이 빠졌으면 보낸 구간에서 그 뒤로 가장 가까운 남은 아이템을, 뒤에 없으면 앞에서 가장 가까운 것을 씁니다. 같은 배치에 그 목록을 옮기는 `ScrollTo`가 있으면 `ScrollTo`를 따릅니다.
- 처음 보이는 아이템이 0번이면 Host는 구간을 옮기지 않습니다. 그때는 Compose의 규칙 그대로입니다.
- Host는 같은 자리, `item_count`가 바뀐 만큼 옮긴 자리, 그다음 가까운 자리부터의 순서로 key를 찾습니다. 끝에만 더해지는 목록은 key 하나만 비교합니다.
- **초점을 가진 아이템 (이슈 #1396, [leader 승인], 2026-12-28).** 키보드 초점이 안에 있는 아이템은 화면 밖으로 나가도 Host가 계속 생성하고 Renderer가 계속 조합합니다. 입력기가 조합하던 글도 그대로입니다. 초점이 다른 곳으로 옮겨 가거나 아이템이 데이터에서 빠지면 놓습니다. 목록마다 많아야 하나입니다.
- 수용 기준: 아이템 10,000개 목록에서 생성된 노드 수가 가시 범위와 버퍼에 비례합니다. **(통과: Host 측은 가시 20 + 버퍼 4 요청에 아이템 28개. Renderer 측은 2026-09-22 확인, `fr8_the_visible_range_is_requested_and_only_that_window_exists`와 `fr8_the_request_widens_the_visible_range_by_the_buffer`와 `fr8_the_window_is_drawn_at_the_requested_global_offset`이 창 바깥이 존재하지 않는 것까지 봅니다)**
- 수용 기준: 화면 높이를 채우는 `Row` 안의 `LazyColumn`은 `weight`만 받은 경우에도 Row가 주는 높이를 채웁니다. 아이템이 모두 크기 0인 목록은 한 윈도우에 정착하고 경계 호출을 되풀이하지 않습니다. **(2026-09-21 통과)**
- 수용 기준 (#1395, #1396. 아직 통과를 확인하지 않았습니다):
  1. 아이템 1,000개의 목록을 추정 높이보다 큰 아이템까지, 그 아이템의 중간 오프셋으로 스크롤하고 앞에 200개를 넣으면, 처음 보이는 key와 오프셋이 앞뒤로 같고 그 사이 어느 프레임에도 빈 자리가 보이지 않습니다. 200개를 다시 빼도 같습니다. `LazyColumn`, `LazyRow`, `LazyGrid` 모두 봅니다. 그리드는 한 줄의 칸 수의 배수로 넣고 뺍니다 (fr8_items_put_before_the_window_keep_the_place).
  2. 처음 보이는 아이템이 0번인 목록에 앞에 200개를 넣으면 목록은 맨 위에 머물러 새 아이템을 보입니다 (fr8_a_list_at_its_first_item_follows_compose).
  3. 끝에 아이템을 더하는 목록은 자리를 찾느라 부르는 key 함수가 한 번입니다 (fr8_appending_looks_up_one_key).
  4. 1,000개 중 3번 아이템의 입력 칸에 초점을 두고 끝까지 스크롤한 뒤 입력하면 그 칸에 글이 들어가고, Host의 핸들러도 그 글을 받습니다. 그동안 생성된 아이템은 구간의 개수에 하나를 더한 것입니다. 초점을 다른 곳으로 옮기면 하나가 줄어듭니다 (fr8_a_focused_item_stays_while_out_of_sight).
  5. 늘어난 이벤트와 `item_index`가 프로토콜 벡터에서 Rust와 Kotlin 사이를 같은 바이트로 왕복합니다 (fr8_range_records_round_trip_through_the_protocol_vectors).

### FR-9 스트리밍 텍스트 (`Done`)
긴 텍스트가 점진적으로 늘어나는 경우를 위해 Text 노드에 `AppendText` 명령을 둡니다(태그 8, 16바이트). 전체 문자열이 아니라 늘어난 꼬리만 보냅니다. Host는 추가분을 모아 프레임당 노드별 1건으로 flush하며, flush 지점은 `render_frame`입니다.
- 수용 기준: 초당 100회 추가되는 스트리밍 중에도 스크롤과 입력이 끊기지 않습니다. **(통과: Host 측은 36KB 텍스트에서 배치 64바이트 미만, 스트리밍 프레임 p99 125ns. Renderer 측은 2026-09-22 확인, `fr9_only_the_tail_is_sent_and_the_node_keeps_what_it_had`와 `fr9_append_text_grows_the_node_without_recomposing_anything_else`가 꼬리만 받아 붙이고 형제를 다시 그리지 않는 것을 봅니다)**

### FR-12 이벤트 소비(consume) (`Agreed`)
Dioxus 0.7의 이벤트 핸들러는 반환값이 없습니다. 그래서 핸들러가 **이벤트 객체에 소비 표시를 남기고**, 경계가 그 값을 읽어 `MutationBatch.result`로 돌려줍니다. 웹의 `preventDefault()`, Compose의 `PointerInputChange.consume()`과 같은 모델입니다.

```rust
rsx! {
    TextField {
        on_key_down: move |event| {
            if event.key() == Key::Enter && !event.shift_key() {
                submit();
                event.consume();   // Renderer의 onKeyEvent가 true를 반환합니다
            }
        }
    }
}
```

Renderer 측 규칙:
- `Modifier.onKeyEvent`에 연결합니다. `onPreviewKeyEvent`는 전역 단축키처럼 가로채야 하는 경우에만 씁니다.
- **IME 조합 중에는 키 이벤트를 Host로 보내지 않습니다.** 조합 중의 Enter는 제출이 아니라 조합 확정입니다. 이를 어기면 한글 입력 중 Enter에서 조합 중이던 글자가 사라진 채 제출됩니다(FR-5).
- 포인터 이벤트도 같은 방식으로 `PointerInputChange.consume()`에 대응시킵니다.

Host 측 규칙:
- 핸들러 실행 중에 Renderer를 동기로 호출하지 않습니다(재진입 금지). 상태만 바꾸고 프레임 요청으로 넘깁니다.
- 수용 기준: 멀티라인 TextField에서 Enter는 제출되고 줄바꿈이 생기지 않으며, Shift+Enter는 줄바꿈만 생기고 제출되지 않습니다. 한글 조합 중 Enter는 조합만 확정합니다.

#### 12.1 모든 키를 Host로 보냅니다 (소유자 승인 2026-10-25, 이슈 #100)

지금 Host가 받는 키는 Enter 하나입니다. DOM의 `onkeydown`을 HTML 경로에서 쓰려면 눌린 모든 키가 필요합니다. 새 이벤트 태그 없이 기존 `KeyDown`(이벤트 태그 6)의 페이로드를 넓힙니다.

- 고정 20바이트 레코드를 머리와 길이 붙은 문자열 꼬리로 바꿉니다. 문자열 꼬리는 `TextChanged`와 같은 규약입니다(PR-4).
- 새 칸:
  - `code: u32`. 물리 키이고 USB HID usage 값입니다. 배열이 달라도 같은 자리의 키는 같은 값입니다.
  - `text`. DOM `key` 문자열입니다(`"ArrowDown"`, `"a"`). 길이 붙은 문자열이고 꼬리에 놓입니다.
  - `repeat: bool`. 누르고 있어서 반복된 이벤트면 참입니다.
- 수정자 네 개(`shift`, `ctrl`, `alt`, `meta`)는 그대로입니다. 기존 `key: Key` 열거형도 유지합니다.
- 스키마 해시가 바뀝니다. `KeyDown` 페이로드가 고정 길이가 아니게 되므로 프로토콜 벡터와 생성 코덱이 다시 만들어집니다.

수용 기준:
1. 방향키, Escape, Tab, 문자 키를 누르면 각각 올바른 `code`와 `text`로 `KeyDown`이 옵니다(fr12_every_key_reaches_the_host_with_code_and_text).
2. 키를 누르고 있으면 첫 이벤트만 `repeat = false`이고 나머지는 `true`입니다(fr12_held_key_marks_repeat).
3. IME 조합 중에는 어떤 키도 Host로 가지 않습니다. 기존 규칙 그대로입니다(fr12_no_key_reaches_the_host_during_composition).
4. 핸들러가 소비한 키는 이전처럼 Renderer가 처리하지 않습니다(fr12_consumed_key_is_not_handled_by_the_renderer).
5. `KeyDown`의 `text`가 레코드 밖을 가리키면 `ProtocolError`이고 프로세스는 계속 돕니다(nfr7_malformed_key_down_text_is_a_protocol_error).

#### 12.2 메뉴와 목록이 쓰는 키에 이름을 줍니다 (이슈 #476)

요청한 쪽: darkpyonix-ember. 서랍과 팝업 메뉴를 Esc로 닫고 화살표로 목록을 움직이려면 `text` 문자열을 비교해야 했습니다. `Key` 열거형에 `Escape=3, Tab=4, Backspace=5, Delete=6, ArrowUp=7, ArrowDown=8, ArrowLeft=9, ArrowRight=10, Home=11, End=12, PageUp=13, PageDown=14`를 `Other=2` 뒤에 덧붙입니다. 12.1의 "기존 `key: Key` 열거형도 유지합니다"는 이렇게 덧붙이는 것을 막지 않습니다. 기존 태그는 움직이지 않으며, 이 값들을 모르는 이전 Renderer는 계속 `Other`를 보냅니다. `code`와 `text`는 그대로 실립니다. 스키마 해시가 바뀝니다.

수용 기준:
1. 새 키마다 태그가 위 값이고 인코딩 후 디코딩해도 같습니다(fr12_named_keys_are_appended_and_round_trip).
2. Renderer가 Compose의 해당 키를 각 이름으로 보냅니다(fr12_named_keys_map_to_their_protocol_key).

**기능 키와 메뉴 키**(이슈 #717). `Key`에 `F1`부터 `F12`(15부터 26)와 `ContextMenu`(27)를 덧붙입니다(추가 전용). Renderer는 Compose의 해당 키를 그 이름으로 보냅니다. Shift+F10은 Shift 수정자를 가진 `F10`입니다. 수용 기준: F2, F12, Shift+F10, Menu 키가 각각 그 이름과 수정자로 옵니다(fr12_function_and_context_menu_keys).

### FR-10 Modifier 값 모델 (`Done`)
Modifier는 값 리스트로 직렬화합니다. 예: `[Padding(16), FillMaxWidth, Background(argb), Clickable(handler_id)]`. Renderer는 이를 `Modifier` 체인으로 재구성합니다.
- 수용 기준: 스키마의 모든 Modifier 변형이 인코딩 후 디코딩해도 같습니다(`fr10_every_modifier_variant_in_the_vector_round_trips`). **(통과)**
- 수용 기준: 값 리스트가 순서대로 Compose 체인으로 다시 서고, 순서가 결과에 반영됩니다(`fr10_modifier_list_rebuilds_the_compose_chain`). **(통과)**

기준을 2026-09-22에 적었습니다. 그 전까지 이 항목에는 수용 기준이 하나도 없었고, 기준 없는 요구사항은 검증할 것이 없어서 영원히 `Agreed`에 머무릅니다. 두 테스트는 그 전부터 있었습니다.

### FR-13 디자인 프리미티브 (`Done`)
위젯만으로는 디자인을 할 수 없습니다. 스키마에 **값 모델**이 필요합니다. 값은 고정 레이아웃 레코드(PR-4)를 넘어야 하므로, Modifier 한 변형이 쓸 수 있는 공간은 `(tag: u16, first: u64, second: u64)`뿐입니다. 아래 프리미티브는 모두 이 한도 안에 들어갑니다.

원칙: **역할(role)을 우선하고 리터럴은 탈출구로 둡니다.** 역할은 FR-14의 디자인 시스템이 해석하고, 리터럴은 그대로 그립니다.

#### 13.1 색: `Color`와 `ColorRole`, 그리고 `Paint`
- `Color`는 `u32` ARGB 한 개입니다(`#[repr(transparent)]`). 그라데이션과 이미지 브러시는 넣지 않습니다.
- `ColorRole`은 의미 슬롯입니다: `Primary`, `OnPrimary`, `Secondary`, `OnSecondary`, `Surface`, `OnSurface`, `SurfaceVariant`, `OnSurfaceVariant`, `Background`, `OnBackground`, `Outline`, `OutlineVariant`, `Error`, `OnError`, `SurfaceContainer`, 그리고 13.1-2의 강조색 계열 8개와 13.1-3의 코드 색 역할 23개.
- `Paint`는 둘 중 하나입니다: `Paint::Role(ColorRole)` 또는 `Paint::Literal(Color)`. `u64` 하나로 인코딩합니다(상위 32비트 = 종류, 하위 32비트 = 값).
- 색을 받는 자리는 전부 `Paint`를 씁니다. 색 표현이 스키마에 두 번 등장하지 않게 하기 위해서입니다.
- 수용 기준: `Modifier::Background(Paint::Role(ColorRole::Surface))`와 `Modifier::Background(Paint::Literal(Color::rgb(0x1B1B1F)))`가 같은 레코드 길이로 왕복하고, 디코드 결과가 입력과 같습니다.

#### 13.1-2 세 번째 강조색과 강조 컨테이너
`Tertiary`, `OnTertiary`, `PrimaryContainer`, `OnPrimaryContainer`, `SecondaryContainer`, `OnSecondaryContainer`, `TertiaryContainer`, `OnTertiaryContainer`를 추가합니다(태그 16~23).

**이유는 색이 크롬이 아니라 내용인 화면입니다.** 강조색 둘과 페이지 하나로는 버튼과 막대와 제목까지는 말할 수 있지만, 과목마다 색이 다른 타일 격자, 기분 선택기, 비용 패널 옆의 합계 패널은 말할 수 없습니다. 그런 화면에는 **서로 친척으로 읽히고, 읽기 표면은 아니며, 본문이 얹힐 만큼 조용한** 채움이 몇 개 필요한데, 어휘에 그것을 가리키는 말이 없었습니다. 유일한 방법은 리터럴이었고, 리터럴은 디자인 시스템이 영영 보지 못하는 색입니다.

- **컨테이너는 강조색의 낮은 불투명도가 아닙니다.** 불투명도는 뒤에 무엇이 있는지 이미 알 때만 의미가 있고, 역할은 뒤에 무엇이 있는지 아무도 모르는 시점에 답해야 합니다. 그래서 컨테이너는 각각 표의 한 색이고, 각각 자기 잉크를 가집니다.
- 컨테이너 3개는 **본문 기준(4.5:1)** 으로 자기 잉크와 대비를 지킵니다. 채움 위에 이름표만 올리는 것이 아니라 문단이 얹히는 것이 존재 이유이기 때문입니다. `Tertiary`/`OnTertiary`는 다른 강조색과 같은 3:1입니다.
- 컨테이너 3개는 각각 `Background`와 구분되어야 합니다. 보이지 않는 틴트는 없는 패널입니다.
- **세 컨테이너끼리는 구분을 요구하지 않습니다.** Material 3의 기준 배색에서 primary와 secondary 컨테이너는 한 팔레트의 이웃한 톤이라 10단계 남짓 떨어져 있고, 그것은 공개된 배색이지 실수가 아닙니다. 한눈에 갈라지는 채움 세 개가 필요한 호출자는 tertiary 쌍을 씁니다.
- 수용 기준: 6개 디자인 시스템 × 2개 명암 전부에서 컨테이너 3쌍이 4.5:1을 넘고, `Tertiary`가 3:1을 넘으며, 컨테이너 3개가 `Background`와 구분됩니다. **(2026-09-21 통과: `tokens.rs`의 `fr14_on_roles_stay_readable`, `fr14_surface_variant_is_visible_against_the_page_and_the_surface`)**

#### 13.1-3 코드 색 역할 (`Done`)

대화 화면은 코드를 보여 줍니다. 코드 블록과 diff입니다. 지금 Host 쪽 강조기(tree-sitter 같은)가 토큰을 칠하려면 `Paint::Literal`밖에 없고, 그러면 같은 색이 일곱 시스템과 두 명암에 똑같이 박힙니다. 다크 모드에서 라이트용 주석 회색이 사라지는 일이 정확히 그것입니다.

- **코드 색도 역할입니다.** `ColorRole`에 아래를 덧붙입니다(태그 24부터, 추가 전용). 강조기는 토큰의 종류를 역할로 바꿔 스팬(FR-26)의 `Paint::Role`로 보냅니다. 스팬 레코드는 이미 `Paint`를 싣고 있으므로 **글자색을 위해서는 와이어 형식이 바뀌지 않습니다.** 바뀌는 것은 역할 열거형과 토큰 표의 길이뿐입니다. 역할은 Rust 스키마(`schema.rs`)의 `ColorRole`에 정의하고 Kotlin 쪽은 codegen이 생성합니다(FR-7).

| 태그 | 역할 | 무엇을 칠하는가 | tree-sitter 이름 예 |
|---|---|---|---|
| 24 | `SyntaxKeyword` | 예약어, 제어 흐름 | `keyword`, `keyword.*` |
| 25 | `SyntaxString` | 문자열과 문자 리터럴 | `string`, `character` |
| 26 | `SyntaxComment` | 주석, 문서 주석 | `comment`, `comment.documentation` |
| 27 | `SyntaxNumber` | 숫자 리터럴 | `number`, `float` |
| 28 | `SyntaxConstant` | 불, null, 열거 멤버, 상수 | `constant`, `constant.builtin`, `boolean` |
| 29 | `SyntaxType` | 타입 이름, 트레잇, 인터페이스 | `type`, `type.builtin` |
| 30 | `SyntaxFunction` | 함수와 메서드 이름 | `function`, `function.method`, `constructor` |
| 31 | `SyntaxVariable` | 변수, 매개변수 | `variable`, `variable.parameter` |
| 32 | `SyntaxProperty` | 필드, 속성, 객체 키 | `property`, `field` |
| 33 | `SyntaxOperator` | 연산자 | `operator` |
| 34 | `SyntaxPunctuation` | 괄호, 구분자 | `punctuation.*` |
| 35 | `SyntaxTag` | 마크업 태그 이름 | `tag` |
| 36 | `SyntaxAttribute` | 마크업 속성 이름 | `attribute` |
| 37 | `SyntaxEscape` | 문자열 안의 이스케이프, 정규식 | `string.escape`, `string.regexp` |
| 38 | `SyntaxMacro` | 매크로, 데코레이터, 애너테이션, 전처리기 | `function.macro`, `attribute`(언어별), `preproc` |
| 39 | `DiffAdded` | 더해진 줄의 표시와 글자 | `diff.plus` |
| 40 | `DiffRemoved` | 지워진 줄의 표시와 글자 | `diff.minus` |
| 41 | `DiffModified` | 바뀐 줄의 여백 표시 | `diff.delta` |
| 42 | `DiffAddedContainer` | 더해진 줄의 배경 | |
| 43 | `DiffRemovedContainer` | 지워진 줄의 배경 | |
| 44 | `DiffAddedEmphasis` | 더해진 줄 안에서 실제로 바뀐 글자의 배경 | |
| 45 | `DiffRemovedEmphasis` | 지워진 줄 안에서 실제로 바뀐 글자의 배경 | |
| 46 | `HoverHighlight` | 포인터가 머무는 범위의 배경, 반투명 | |
| 47 | `StackFrameHighlight` | 디버거가 멈춘 줄의 배경, 반투명(FR-97) | |
| 48 | `FocusedStackFrameHighlight` | 사용자가 고른 스택 프레임 줄의 배경, 반투명(FR-97) | |

- 고른 기준은 tree-sitter 강조 이름, VS Code의 의미 토큰 종류, TextMate 범위가 공통으로 나누는 것입니다. 셋 다 이것보다 잘게 나누지만, 잘게 나눈 이름은 대부분 이 중 하나로 접히고(`keyword.return`은 `SyntaxKeyword`), 일곱 시스템 × 두 명암의 표를 사람이 참조와 대조할 수 있는 크기여야 합니다(INTENT D14). 어디에도 맞지 않는 토큰은 칠하지 않고 본문 잉크(`OnSurface`)로 둡니다.
- **강조기와 언어 지식은 Host 쪽에 있습니다.** 마크다운(FR-26)과 같은 규칙입니다. 이름에서 역할로 가는 표는 Host 쪽 편의 함수이고, Renderer는 언어를 모릅니다.
- **줄 배경은 노드의 배경입니다.** diff 한 줄은 `Modifier::Background(Paint::Role(DiffAddedContainer))`를 단 줄이고, 줄 안의 글자 배경(`*Emphasis`)은 스팬의 배경 `Paint`가 싣습니다(FR-26).
- **대비 기준**: 문법 역할 열다섯(24-38)은 코드 블록이 놓이는 `SurfaceContainer` 위에서 본문 기준 4.5:1을 지킵니다. 주석도 예외가 아닙니다. 흐리게 보이는 것은 색조와 명도로 하되 읽을 수 있어야 하고, 읽을 수 없는 주석은 없는 주석입니다. `DiffAdded`/`DiffRemoved`는 자기 컨테이너 위에서 4.5:1을, 두 컨테이너 위의 `OnSurface`도 4.5:1을 지킵니다. `*Emphasis`는 같은 줄의 컨테이너와 구분되어야 합니다. 더해진 줄과 지워진 줄은 색만으로 구분하지 않습니다(줄 머리의 `+`, `-`는 Host가 그대로 둡니다). 적록 색각 이상에서 두 배경은 같아 보일 수 있기 때문입니다.
- **값은 디자인 시스템마다 다릅니다.** 각 시스템의 표가 그 플랫폼의 대표 코드 편집기 배색에서 옵니다(INTENT D14, 참조 이미지). Cupertino와 Liquid Glass는 Xcode의 기본 라이트·다크, Fluent는 VS Code의 Light+/Dark+, GNOME은 GtkSourceView의 Adwaita와 Adwaita-dark, Breeze는 KSyntaxHighlighting의 Breeze Light/Dark입니다.
- **Material 3과 Deepin은 공개된 코드 배색이 없으므로 그 시스템의 기반 색 역할에서 유도합니다.** INTENT D14의 예외이고, 유도 규칙은 아래와 같습니다. 같은 시스템, 같은 명암의 표에서 읽습니다.
  - 문법 역할은 기반 역할 하나의 값을 그대로 가져옵니다.

    | 코드 역할 | 가져오는 기반 역할 |
    |---|---|
    | `SyntaxKeyword`, `SyntaxTag` | `Primary` |
    | `SyntaxType`, `SyntaxAttribute`, `SyntaxMacro` | `Secondary` |
    | `SyntaxString` | `Tertiary` |
    | `SyntaxFunction` | `OnPrimaryContainer` |
    | `SyntaxProperty` | `OnSecondaryContainer` |
    | `SyntaxNumber`, `SyntaxConstant` | `OnTertiaryContainer` |
    | `SyntaxEscape` | `Error` |
    | `SyntaxVariable` | `OnSurface` |
    | `SyntaxComment`, `SyntaxOperator`, `SyntaxPunctuation` | `OnSurfaceVariant` |

  - `DiffRemoved`는 `Error`입니다. `DiffAdded`는 `Error`의 HCT 톤과 채도를 그대로 두고 색상(hue)만 145도(초록)로 돌린 색입니다. 두 시스템 모두 성공을 뜻하는 기반 역할이 없고, 지워진 줄과 더해진 줄이 같은 무게로 읽혀야 하기 때문입니다. `DiffModified`는 `Tertiary`입니다.
  - 컨테이너는 짝이 되는 잉크(`DiffAdded`, `DiffRemoved`)를 `SurfaceContainer` 위에 라이트 12%, 다크 20% 불투명도로 겹친 결과의 불투명한 색이고, `*Emphasis`는 같은 방법으로 라이트 30%, 다크 40%입니다.
  - 이렇게 얻은 값이 위의 대비 기준을 지키지 못하면, 색상과 채도는 그대로 두고 HCT 톤만 기준을 넘는 첫 값까지 옮깁니다. 라이트에서는 어둡게, 다크에서는 밝게입니다. 다른 기반 역할에서 온 두 문법 역할이 같은 색이 되는 것은 허용하고, 같은 기반 역할에서 온 역할끼리는 원래 같습니다.
  - 유도는 빌드 시점에 Rust의 토큰 표를 만들 때 한 번 합니다. 값은 다른 다섯 시스템과 같이 표에 적힌 색이고, Renderer가 실행 중에 계산하지 않습니다.
- **호버 강조(이슈 #1090).** `HoverHighlight`(46)는 포인터가 머무는 범위를 칠하는 배경입니다. 다른 코드 역할과 달리 **반투명**합니다. 그 위의 글자와 선택이 비쳐 보여야 하기 때문입니다. 각 디자인 시스템이 자기 값을 주고, 참조는 Code-OSS의 `editor.hoverHighlightBackground`입니다. 범위 배경 장식(FR-38 항목 22, 이슈 #542)이 Diff 역할과 함께 이 역할도 받습니다. 테스트: `fr38_hover_highlight_role_is_translucent`(Renderer 쪽, 모든 디자인 시스템에서 풀린 색의 알파가 1보다 작음)와 이 역할을 단 `RangeBackground`의 왕복.
- **앱이 덮어쓸 수 있습니다.** 14.10의 팔레트가 이 역할들에도 똑같이 적용됩니다. 앱이 자기 코드 배색을 가지려면 이 역할들을 팔레트에 넣으면 됩니다.
- 비용: `ColorRole`이 23개에서 45개로, 토큰 표가 시스템당 23행에서 45행으로 늡니다. 빌드 시점에 Renderer 바이너리로 들어가는 표이고 런타임에 경계를 넘지 않습니다(14.4). Rust의 `DesignTokenTable.colors`가 `[ColorToken; 45]`가 되며, `tokens.rs`와 `design-systems/`의 Kotlin 표를 비교하는 테스트가 새 행도 비교합니다.

수용 기준:
1. 일곱 시스템 × 두 명암에서 문법 역할 열다섯이 `SurfaceContainer` 위에서 4.5:1을 넘고, diff 잉크가 자기 컨테이너 위에서 4.5:1을 넘으며, `*Emphasis`가 같은 줄의 컨테이너와 구분됩니다. Rust 표 테스트로 확인합니다. [**증명됨**: `fr13_1_3_code_colours_hold_their_contrast_in_every_system`]
2. Rust 코드 한 토막을 강조해 보낸 `Text`가 라이트와 다크에서 서로 다른 색으로 그려지고, 와이어에는 리터럴 색이 하나도 없습니다(스팬의 `Paint` 종류가 전부 `Role`). [**증명됨**: 라이트와 다크에서 다르게 그려지는 것은 `fr13_1_3_a_keyword_is_drawn_differently_by_scheme_and_by_system`. 강조한 Rust 코드의 배치를 디코드해 스팬의 `Paint`가 전부 `Role`이고 리터럴이 없음을 `fr13_1_3_highlighted_rust_text_carries_no_literal_colour_on_the_wire`가 와이어에서 직접 확인합니다]
3. 같은 코드 블록이 최소 두 시스템에서 다른 키워드 색으로 그려집니다. 일곱 번 같은 색이면 실패입니다. [**증명됨**: `fr13_1_3_keyword_colour_differs_between_systems`, `fr13_1_3_a_keyword_is_drawn_differently_by_scheme_and_by_system`]
4. 역할을 추가해도 위젯 정의와 속성·Modifier 스키마가 바뀌지 않습니다(FR-14.1 회귀 검사). [**증명됨**: `fr13_1_3_code_roles_leave_widget_property_and_modifier_schemas_unchanged`(위젯, 속성, Modifier 스키마의 수와 해시를 기록해 두고 비교)]
5. Material 3와 Deepin의 코드 역할 값이 위의 유도 규칙으로 그 시스템의 기반 역할에서 다시 계산한 값과 같습니다. Rust 표 테스트로 확인합니다. [**증명됨**: `fr13_1_3_derived_code_colours_follow_the_rule`(Material 3와 Deepin, 두 명암)]

#### 13.2 타이포그래피
- `TypeRole`은 9단 사다리입니다: `Display`, `Headline`, `Title`, `Subtitle`, `Body`, `BodyStrong`, `Label`, `Caption`, `Mono`. 세 디자인 시스템의 타입 스케일이 모두 이 사다리에 대응합니다.
- `Text`의 속성으로 개별 재정의를 둡니다. 각각 독립된 `SetProp`이라서 FR-4의 변경분 전송이 유지됩니다.
  - `type_role`, `font_size`(sp), `font_weight`(100~900), `line_height`, `letter_spacing`, `color`(`Paint`), `text_align`(`Start|Center|End|Justify`), `max_lines`, `overflow`(`Clip|Ellipsis|Visible`)
- `type_role`만 지정한 Text는 디자인 시스템이 정한 크기·굵기·행간·자간을 그대로 씁니다. 재정의 속성이 있으면 그 축만 덮어씁니다.
- **서체는 그 기계의 UI 서체입니다.** 디자인 시스템이 정하지 않고 Host는 더더욱 정하지 않습니다. Renderer가 플랫폼의 UI 서체를 이름으로 찾아 쓰고, 없으면 툴킷 기본으로 떨어집니다. macOS는 SF, Windows는 Segoe UI, GNOME은 Adwaita Sans나 Cantarell, KDE는 Noto Sans입니다.
  - **디자인 시스템별로 가르지 않습니다.** macOS에서 Material 3를 고른 화면도 SF로 나옵니다. 창 하나가 그 기계의 다른 창들과 같은 글자로 읽히는 것이, 그 화면이 Roboto로 읽히는 것보다 중요합니다. 어느 서체를 쓸지는 디자인 시스템의 축이 아니라 기계의 성질입니다.
  - **번들하지 않습니다.** 설치된 것 중에서 고르므로 배포 용량이 늘지 않고 라이선스가 걸리지 않습니다.
  - 사다리(크기·굵기·행간·자간)는 그대로 디자인 시스템의 것입니다. 바뀌는 것은 그 사다리를 무엇으로 새기느냐뿐입니다.
  - 2026-09-24까지 일곱 시스템이 전부 Helvetica로 그려지고 있었습니다. `FontFamily.Default`가 macOS에서 그것으로 풀리기 때문이고, 그래서 화면이 네이티브 컨트롤이 아니라 그려 놓은 그림처럼 읽혔습니다. 글자 가장자리 전이 폭을 재면 우리 1.10픽셀, 네이티브 1.27픽셀로 흐린 것이 아니었고, 다른 서체였습니다.
- 수용 기준: `Text { type_role: Title }` 한 개는 `SetProp` 1건만 보냅니다. `font_size`만 바꾸면 추가 `SetProp` 1건만 전송됩니다. 그리고 어느 디자인 시스템으로 그리든 본문 서체가 그 기계의 UI 서체입니다.

#### 13.3 모양: `Shape`와 `Border`
- `Modifier::Shape { top_start, top_end, bottom_end, bottom_start }`, f32 4개를 `u64` 2개에 담습니다.
- `Modifier::ShapeRole(ShapeRole)`, `None|ExtraSmall|Small|Medium|Large|Full`. 실제 반지름은 디자인 시스템이 정합니다. Material 3의 12dp, HIG의 연속 곡률 느낌, Fluent의 4dp가 여기서 갈립니다.
- `Modifier::Border { width, paint }`, `first` 하위 32비트에 너비, `second`에 `Paint`.
- 테두리와 모양은 서로 독립입니다. Renderer는 `ShapeRole`/`Shape` 중 마지막에 적용된 것을 클립과 테두리 모두에 씁니다.
- **`ShapeRole::Full`은 어떤 높이에서도 알약 모양입니다**(이슈 #310, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 양 끝은 노드의 짧은 변의 절반을 반지름으로 하는 반원이며, Renderer가 노드가 측정된 크기에서 계산합니다. 앱은 높이에 따라 달라지는 반지름을 보내지 않습니다. 일곱 디자인 시스템의 `Full` 행은 1000dp 이상이고, Renderer는 1000 이상인 반지름을 dp 값이 아니라 50퍼센트 모서리로 그립니다. 다른 모서리가 연속 곡률인 Cupertino와 LiquidGlass에서도 `Full`은 원호의 캡슐입니다. 배경, 테두리, 자르기, 그림자, 누름 피드백이 같은 윤곽을 씁니다. 와이어는 바뀌지 않습니다(`Full`은 태그 6). 퍼센트 반지름 수정자는 두지 않습니다. 수용 기준:
  1. `ShapeRole::Full`이 태그 6으로 인코딩되고 왕복하며, 태그 7은 역할이 아닙니다(`fr13_shape_role_full_round_trips_at_its_tag`).
  2. 스키마의 `ShapeRole` 목록이 `None=1`부터 `Full=6`까지이고 `Full`이 마지막입니다(`fr13_shape_role_schema_lists_full_last`).
  3. `Modifier.shape_role(ShapeRole::Full)` 빌더가 `ShapeRole(Full)` 수정자를 보냅니다(`fr13_modifier_shape_role_builder_sends_full`).
  4. 일곱 디자인 시스템의 토큰 표에서 마지막 모양 행이 `Full`이고 반지름이 1000dp 이상입니다(`fr13_full_is_the_pill_radius_in_every_design_system`).
  5. 일곱 디자인 시스템 모두에서 `ShapeRole.Full`의 윤곽이 200x40에서는 네 모서리 20, 200x80에서는 네 모서리 40인 둥근 사각형입니다(`fr13_shape_role_full_outline_is_half_the_height_in_every_design_system`).
  6. 배경을 칠한 200x40 상자와 200x80 상자가 각각 반지름 20dp, 40dp인 캡슐과 픽셀 단위로 일치합니다. Material 3, Cupertino, Fluent, LiquidGlass에서 확인합니다(`fr13_shape_role_full_is_a_pill_at_any_height_material3`, `..._cupertino`, `..._fluent`, `..._liquid_glass`).
  7. `Clip(true)`와 4dp 테두리를 가진 200x80 알약에서 더 큰 자식이 캡슐 밖으로 보이지 않고, 테두리가 양 끝의 반원을 따라 그려집니다(`fr13_shape_role_full_clip_and_border_follow_the_pill_material3`, `..._cupertino`).

#### 13.4 간격과 배치
- `SpaceRole`: `None|Xs|Sm|Md|Lg|Xl|Xxl`. 밀도가 디자인 시스템마다 다른 부분이라 리터럴 dp보다 역할이 먼저입니다.
- `Modifier::PaddingRole(SpaceRole)`, 기존 `Modifier::Padding(f32)`는 유지합니다.
- `Modifier::PaddingEach { start, top, end, bottom }`, f32 4개.
- `Modifier::Weight(f32)`, `RowScope`/`ColumnScope`의 weight입니다. 부모 데이터이므로 자식을 쌓는 레이아웃만 적용할 수 있고, 자식을 세로로 쌓는 컨테이너(`Card`, `Surface`, `ScrollColumn`)도 `Column`과 같게 적용합니다. 몫이 되는 축은 부모가 쌓는 축입니다: `Column` 아래에서는 높이, `Row` 아래에서는 너비이며, `Box`처럼 쌓지 않는 부모 아래에서는 어느 축도 정하지 않습니다.
  - 채우는 `weight` 자식은 부모의 경계를 넘지 않습니다 `[leader, 2026-12-04, 이슈 #1171]`. 최소 내재 크기(FR-70)는 다른 가중치 형제의 몫에서 먼저 가져오고, 그래도 부족하면 부모의 경계가 이기며 최소 크기는 비례해서 줄어듭니다. 아주 좁은 창에서는 낱말이 잘릴 수 있지만, Compose의 정확한 몫을 따르면 한 글자씩 줄바꿈되는 문제(#427)가 돌아오기 때문입니다(fr70_weighted_child_keeps_its_min_width_inside_the_parent, fr70_weighted_child_wider_than_the_parent_stops_at_the_parent_edge).
- `Modifier::WeightUnfilled(f32)`(빌더 `Modifier::weight_unfilled(f32)`, 와이어 태그 `48`, `[provisional, #981]`): Compose `Modifier.weight(w, fill = false)`에 대응합니다. `Weight`와 같은 가중치 슬롯을 공유하며, 부모가 배분한 몫을 최대 제약으로만 넘기고 최소 제약은 0으로 둡니다. 짧은 자식은 내재 크기만 차지해 형제가 바로 옆에 놓이고, 긴 자식은 남은 공간(몫) 이하로 줄어들거나 말줄임됩니다. `Row`, `Column`과 세로 쌓기 컨테이너(`Card`, `Surface`, `ScrollColumn`)에 모두 적용됩니다.
- 수용 기준: 높이가 정해진 `Surface` 안에서 `weight` 1과 3을 받은 자식 둘이 높이를 1:3으로 나눕니다. **(2026-09-21 통과)**
- 수용 기준(#981): 폭 300px `Row`의 `[짧은 Text(weight_unfilled=1.0), 40px Box]`에서 짧은 Text는 내재 너비(100px 미만)만 차지하고 40px Box가 바로 옆에 붙으며, 폭 200px `Row`의 `[긴 Text(weight_unfilled=1.0), 60px Box]`에서 긴 Text는 남은 140px 이하로 제한되고 60px Box가 200px 안에 온전히 들어갑니다(`WeightUnfilledTest`, `fr13_weight_unfilled_round_trips`).
- `Column`/`Row` 속성: `arrangement`(`Start|Center|End|SpaceBetween|SpaceAround|SpaceEvenly`), `spacing`(f32 dp) 또는 `space_role`, `alignment`(교차축 정렬).
- `Box` 속성: `alignment`(9점 정렬).
- 수용 기준: 위 속성/Modifier가 전부 `(tag, u64, u64)` 안에 들어가고, 인코딩 후 디코딩 결과가 입력과 같습니다.

#### 13.5 고도(elevation)
- `Modifier::Elevation(f32 dp)` 하나만 둡니다. **그림자를 어떻게 그릴지는 디자인 시스템의 규칙입니다.** Material 3는 톤 상승 + 그림자, HIG는 넓고 옅은 그림자, Fluent는 층 그림자 + 가는 스트로크로 같은 값을 다르게 해석합니다.
- 그림자 색·오프셋·블러를 Host가 지정하는 경로는 두지 않습니다. 두면 디자인 시스템이 값만 받는 껍데기가 됩니다.

#### 13.6 스크롤 컨테이너
- `ScrollColumn`: 콘텐츠 전체를 구성하고 세로 스크롤만 붙입니다. 스크롤 위치는 Renderer가 소유합니다(D5).
- `LazyColumn`: FR-8의 윈도잉 프로토콜을 씁니다.
- `LazyRow`: FR-8의 윈도잉 프로토콜을 가로 축에 그대로 씁니다. 프로토콜은 축과 무관하므로 두 번째 윈도잉 규약을 만들지 않습니다.
- 지연되지 않는 가로 스크롤 컨테이너(`ScrollRow`)를 넣습니다. 한동안 "샘플 어디에도 필요가 없다"는 이유로 빼 두었는데, 그것은 샘플을 그렇게 쓰지 않도록 쓴 쪽의 이야기이지 어휘의 이야기가 아닙니다. `ScrollColumn`이 있고 `LazyRow`가 있는데 이것만 없는 것이 설명되지 않습니다. `ScrollColumn`의 축만 바꾼 것이고, 새 프로토콜은 없습니다.

#### 13.7 넣지 않은 것과 이유
| 제외 | 이유 |
|---|---|
| ~~그라데이션, 이미지 브러시~~ | **철회했습니다.** 값을 레코드에 싣지 못한다는 것은 맞지만, 그것이 기능을 뺄 이유는 아닙니다. FR-16이 이미 리소스를 id로 참조하는 길을 냈고, 브러시도 같은 길을 씁니다. FR-23 |
| ~~폰트 패밀리, 커스텀 폰트~~ | **철회했습니다.** 같은 이유입니다. 이름이 아니라 등록된 에셋의 id를 보내면 존재 검증이 런타임으로 밀리지 않습니다. FR-23 |
| 아이콘·이미지 위젯 | 에셋 전달 프로토콜이 따로 필요합니다. 별도 요구사항으로 분리합니다 |
| 애니메이션 스펙(duration, easing) | **Host가 값을 보내는 것은 여전히 넣지 않습니다.** 13.5와 같은 이유입니다. 없던 것은 모션을 말할 방법 자체였고, 그것은 다른 프리미티브와 같이 역할로 말합니다. FR-24 |
| ~~블러/머티리얼(HIG vibrancy)~~ | **철회했습니다.** "세 시스템 공통 축이 아니다"는 것은 역할을 어떻게 해석할지가 시스템마다 다르다는 뜻이지, 말할 수 없다는 뜻이 아닙니다. 다른 모든 프리미티브가 그렇습니다. FR-23.3 |
| 리플 설정 | 디자인 시스템의 규칙입니다(FR-14). 값을 Host가 주면 13.5와 같은 이유로 무너집니다 |
| Host가 보내는 토큰 테이블 | FR-14에서 해석 위치를 Renderer로 정했습니다. 테이블을 보내면 그 결정이 뒤집힙니다 |

#### 13.8 와이어 태그 배정
프리미티브를 구현하려면 고정 태그가 필요합니다. 태그는 한 번 배정하면 재사용하지 않고 뒤에만 덧붙입니다(PR-4).

역할 enum은 모두 1부터 시작합니다. 0은 "보내지 않음"을 뜻하므로 역할 값으로 쓰지 않습니다.

| enum | 값 |
|---|---|
| `ColorRole` | `Primary=1, OnPrimary=2, Secondary=3, OnSecondary=4, Surface=5, OnSurface=6, SurfaceVariant=7, OnSurfaceVariant=8, Background=9, OnBackground=10, Outline=11, OutlineVariant=12, Error=13, OnError=14` |
| `TypeRole` | `Display=1, Headline=2, Title=3, Subtitle=4, Body=5, BodyStrong=6, Label=7, Caption=8, Mono=9` |
| `ShapeRole` | `None=1, ExtraSmall=2, Small=3, Medium=4, Large=5, Full=6` |
| `SpaceRole` | `None=1, Xs=2, Sm=3, Md=4, Lg=5, Xl=6, Xxl=7` |
| `TextAlign` | `Start=1, Center=2, End=3, Justify=4, Left=5, Right=6` |
| `TextOverflow` | `Clip=1, Ellipsis=2, Visible=3` |
| `Arrangement` | `Start=1, Center=2, End=3, SpaceBetween=4, SpaceAround=5, SpaceEvenly=6` |
| `Alignment` | `TopStart=1, TopCenter=2, TopEnd=3, CenterStart=4, Center=5, CenterEnd=6, BottomStart=7, BottomCenter=8, BottomEnd=9` |
| `ButtonVariant` | `Filled=1, Tonal=2, Outlined=3, Text=4, Operator=5, Neutral=6, NeutralSecondary=7` |

`TextAlign`의 `Left=5`와 `Right=6`은 물리 방향입니다(소유자 승인 2026-10-25, 이슈 #92). `Start`와 `End`는 글쓰기 방향을 따라 오른쪽에서 왼쪽 글에서 뒤집히지만, `Left`와 `Right`는 뒤집히지 않습니다. CSS `text-align: left|right`가 물리 방향이라 필요하고, Compose의 `TextAlign.Left`와 `TextAlign.Right`에 대응합니다. 모르는 값은 `ProtocolError`입니다. 수용 기준: RTL 문단에서 `Left`는 왼쪽, `Right`는 오른쪽에 붙고 `Start`는 오른쪽에 붙습니다(fr13_physical_text_align_is_not_flipped_in_rtl).

`Paint`는 `u64` 하나입니다. 상위 32비트가 종류(`Role=1`, `Literal=2`)이고 하위 32비트가 값(`ColorRole` 태그 또는 ARGB)입니다.

위젯 태그: 1-9는 13.8 시점의 어휘이고, 10-25는 FR-15.2가 배정합니다.

Modifier 태그(기존 `Empty=0`~`Clickable=8` 뒤에 덧붙입니다):

| 태그 | Modifier | `first` | `second` |
|---|---|---|---|
| 9 | `PaddingRole` | `SpaceRole`(u32) | 없음 |
| 10 | `PaddingEach` | `start`\|`top` (f32 2개) | `end`\|`bottom` (f32 2개) |
| 11 | `Weight` | `value`(f32) | 없음 |
| 12 | `Shape` | `top_start`\|`top_end` | `bottom_end`\|`bottom_start` |
| 13 | `ShapeRole` | `ShapeRole`(u32) | 없음 |
| 14 | `Border` | `width`(f32) | `Paint`(u64) |
| 15 | `Elevation` | `dp`(f32) | 없음 |

`f32` 2개를 `u64` 하나에 담을 때는 하위 32비트가 첫 번째 값입니다.

**기존 `Modifier::Background`(태그 7)의 필드를 `argb: u32`에서 `paint: u64`로 바꿉니다.** 13.1의 "색을 받는 자리는 전부 `Paint`"를 지키려면 예외를 둘 수 없습니다. 레코드 길이는 그대로이고 스키마 해시만 바뀝니다. M0가 아직 배포되지 않았으므로 태그를 새로 따지 않고 자리를 바꿉니다.

Property 태그(기존 `OnRangeRequested=12` 뒤에 덧붙입니다): `TypeRole=13, FontSize=14, FontWeight=15, LineHeight=16, LetterSpacing=17, Color=18, TextAlign=19, MaxLines=20, Overflow=21, Arrangement=22, Spacing=23, SpaceRole=24, Alignment=25, Variant=26`.

#### 13.9 파괴적 동작과 구분선
목록과 폼을 실제로 그려 보면 13.1~13.8 어휘로는 두 가지를 말할 수 없습니다. 둘 다 새 위젯이나 새 태그 없이 해결합니다.

- **파괴적 동작**: 삭제 버튼은 세 시스템 모두에서 "평범한 버튼인데 라벨만 경고색"입니다. `ButtonVariant`를 하나 더 늘리는 대신, `Button`이 이미 있는 `Color`(태그 18) 속성을 받습니다. 노드가 색을 지정하면 그 값이 variant가 정한 라벨 색을 덮고, 지정하지 않으면 지금까지와 같습니다. 보내는 것은 여전히 `Paint::Role(ColorRole::Error)`이므로 실제 색조는 디자인 시스템이 정합니다.
  - 수용 기준: `fr13_button_label_colour_is_sent_as_a_role` (이 테스트는 지금 dioxus-compose의 `tests/design_primitives.rs`에 있습니다).
- **구분선**: 묶인 목록은 행과 행 사이를 하이라인으로 나눕니다(HIG의 그룹 목록, Material의 Divider, Fluent의 층 스트로크). 애플리케이션 코드가 두께와 색을 들지 않는다는 것이 이 항목의 요점이고, 그 부분은 그대로입니다. 이름도 `Separator` 그대로입니다.

  **2026-09-21 정정**: 이 항목은 원래 "두께는 역할로 표현할 수 없는 상수이므로 라이브러리가 1dp를 들고, `Box` 하나로 그려서 위젯 태그를 늘리지 않는다"고 적혀 있었습니다. 15.2.4가 `Divider`를 태그 17로 넣으면서 그 근거가 둘 다 없어졌습니다. 태그는 이미 늘었고, 두께가 상수라는 전제도 틀렸습니다. Material의 divider와 Fluent의 층 스트로크와 HIG의 그룹 구분선은 두께도 색도 들여쓰기도 서로 다르며, 그것을 정하는 것이 디자인 시스템이 하는 일입니다(FR-14.1). 1dp를 라이브러리에 박아 두면 세 시스템 중 둘이 틀린 굵기로 그려집니다.

  따라서 `Separator`는 `Divider` 하나를 렌더링합니다. 같은 개념에 이름이 둘 있는 상태를 남기지 않되, 애플리케이션 코드가 이미 쓰고 있는 이름은 유지합니다.
  - 수용 기준: `fr13_separator_is_one_divider_so_the_design_system_sets_its_weight` (이 테스트는 지금 dioxus-compose의 `tests/design_primitives.rs`에 있습니다).

#### 13.10 비활성 상태는 보여야 합니다

`Enabled`(태그 3)는 M0부터 있었지만 Renderer에서 하는 일이 클릭을 막는 것뿐이었습니다. 그래서 눌리지 않는 버튼이 눌리는 버튼과 픽셀 단위로 같게 그려졌고, 사용자는 눌러 보고 나서야 알 수 있었습니다. 선택 컨트롤 쪽은 `ControlsStyle.disabledAlpha`로 이미 흐려지고 있었으므로, 같은 개념이 위젯에 따라 있다가 없다가 하는 상태이기도 했습니다.

- **`Enabled = false`는 입력을 막고 동시에 흐려집니다.** 여섯 시스템 모두 비활성 컨트롤을 흐리게 그립니다. 얼마나 흐린지는 디자인 시스템의 값이고(FR-14.1), `ComponentRules`가 컨트롤에 대해 이미 답하고 있는 것과 같은 이름으로 버튼에 대해서도 답합니다. Host가 지정할 속성은 없습니다.
- **새 태그도 새 이벤트도 없습니다.** 이미 보내고 있는 속성을 Renderer가 마저 읽는 것입니다.
- 흐려지는 것은 컨테이너와 라벨 전체입니다. variant마다 비활성 색을 따로 두면 디자인 시스템 하나가 답해야 할 값이 네 개로 늘고, 일곱 번째 시스템이 들어올 때 그만큼 늘어납니다. 노드가 스스로 `Background`나 `Border` 수정자, 또는 `Color` 속성을 지정한 버튼도 비활성이면 그 지정한 채움, 테두리, 글자·아이콘 색을 그대로 두고 같은 비활성 불투명도로 함께 흐려집니다(이슈 #387).
  - 수용 기준: `fr13_a_disabled_button_is_drawn_faded_in_every_design_system`, `fr13_a_disabled_button_fades_the_fill_the_host_named`.

#### 13.11 버튼과 칩의 라벨은 잘리지 않습니다 (`Agreed`)
높이를 40dp 아래로 준 `Button`이 디자인 시스템의 세로 안쪽 여백을 그대로 두면 라벨의 아랫부분이 잘립니다('검색'이 '거새'로 읽힙니다). 컨테이너 자신의 여백이 라벨을 자르는 것은 버그입니다. 여백은 라벨을 컨테이너에서 떼어 놓으려는 것이지, 라벨이 들어갈 자리를 빼앗는 값이 아닙니다.

- **라벨은 컨테이너 자신의 여백에 잘리지 않습니다.** 주어진 높이가 세로 여백과 라벨의 줄 높이를 더한 값보다 작으면, Renderer가 세로 여백을 위아래 똑같이 0까지 줄여서 라벨이 줄 높이 전체를 가지게 하고 가운데에 놓습니다. 0으로 줄여도 들어가지 않을 때만 잘릴 수 있습니다.
- 높이가 넉넉하면 여백은 디자인 시스템이 정한 값 그대로입니다.
- `Chip`은 세로 여백이 없어(높이는 `defaultMinSize`, 라벨은 가운데 정렬) 같은 규칙을 이미 만족합니다. 같은 테스트가 칩도 확인합니다.
  - 수용 기준: `fr13_small_button_keeps_its_label_whole` (모든 디자인 시스템에서 높이 32dp 버튼의 한글 라벨 경계가 버튼 안에 있고, 그 높이가 높이를 넉넉히 준 버튼의 라벨과 같습니다).
- ** 컨테이너 자신의 좌우 여백도 라벨을 자르지 않습니다.** 주어진 너비가 좌우 여백과 라벨의 너비를 더한 값보다 작으면, Renderer가 좌우 여백을 양쪽 똑같이 0까지 줄여서 라벨이 자기 너비 전체를 가지게 합니다. 라벨은 그 뒤에야 잘릴 수 있습니다. 36dp, 44dp 원형 버튼의 한 글자 라벨(`−`, `+`, `▶`)이 Material 3의 24dp 좌우 여백에 밀려 말줄임표 하나로 그려지던 것이 이 경우입니다.
  - 수용 기준: `fr13_short_label_in_a_small_round_button_is_not_ellipsized` (모든 디자인 시스템에서 36dp와 44dp 원형 버튼의 짧은 라벨이 말줄임되지 않고 잘리지 않으며, 버튼 안에 있고, 그 너비가 자기 크기대로 둔 버튼의 라벨과 같습니다).

### FR-14 디자인 시스템과 테마 모드 (`Agreed`)
디자인 시스템은 **토큰 집합 + 컴포넌트 스타일 규칙**의 한 쌍입니다. 속성을 모아 놓은 것이 아닙니다.

지원 대상은 두 단계로 나눕니다.

| 단계 | 디자인 시스템 |
|---|---|
| 1단계 | Material 3, Cupertino, WinUI/Fluent 2 |
| 2단계 | GNOME 50, KDE Breeze, Deepin |
| 3단계 | Liquid Glass |

2단계는 1단계가 동작한 뒤에 추가합니다. 14.1의 추상화가 성립하면 각각 `DesignSystem` 변형 1개와 Renderer 측 테이블 1개, 규칙 구현 1개로 끝나야 하며, 이것이 그 추상화의 실제 검증입니다.

2단계 세 시스템은 구현되어 실행 경로 위에 있습니다. 세 개 모두 `DesignSystem` 변형 1개(태그 4, 5, 6 추가, 기존 태그는 그대로), `tokens.rs`의 토큰 테이블 1개, Renderer의 `ComponentRules` 구현 1개로 끝났고 위젯·속성·Modifier·와이어 포맷은 움직이지 않았습니다. 값은 `design-systems/`의 Kotlin 구현에서 그대로 옮겨 왔습니다.

사본이 둘인데 아무것도 비교하지 않으면 조용히 갈라집니다. 실제로 두 행이 갈라졌습니다. GNOME의 어두운 보조 강조색 위 글자색은 한쪽이 흰색, 다른 쪽이 거의 검정이었고, Breeze의 어두운 패널 색은 한쪽이 뷰 색, 다른 쪽이 `SurfaceVariant` 회색이었습니다. 이제 Rust 쪽 테스트가 `tokens.rs`의 테이블과 `design-systems/`의 Kotlin 리터럴 테이블을 직접 비교합니다. 색, 반경, 간격이 하나라도 다르면 실패합니다. **2026-10-03(INTENT D19): 디자인 시스템은 `compose-multiplatform-core-extended`로 옮겨 갑니다.** 옮긴 뒤 이 비교의 상대는 이 저장소가 고정한 포크 커밋의 표이고, 비교 자체는 그대로 남습니다.

3단계는 Liquid Glass 하나이며, 같은 방식으로 끝났습니다. `DesignSystem` 변형 1개(태그 7), 토큰 테이블 1개, `ComponentRules` 구현 1개입니다. **Cupertino를 대체하지 않고 그 옆에 놓습니다**(INTENT D13). 두 언어는 서로 다른 화면을 만들며 둘 다 지금 쓰입니다.

#### 14.1 추상화
- 위젯은 **역할만 내보냅니다**(FR-13의 `ColorRole`, `TypeRole`, `ShapeRole`, `SpaceRole`, 그리고 `ButtonVariant` 같은 컴포넌트 변형).
- 디자인 시스템은 Renderer 안에 있는 **토큰 테이블 + 컴포넌트 규칙 구현** 한 쌍입니다.
- 따라서 **네 번째 디자인 시스템을 추가할 때 위젯 코드, 속성, Modifier, 와이어 포맷은 건드리지 않습니다.** Rust `DesignSystem` enum에 변형 1개, Kotlin에 테이블 1개와 규칙 구현 1개를 더하면 끝입니다.
- 수용 기준: `DesignSystem`에 변형을 하나 추가했을 때 `widgets.rs`의 위젯 정의와 Modifier/Property 스키마가 변경되지 않습니다.

#### 14.1-2 Apple 자리는 둘입니다: Cupertino와 Liquid Glass

**이름은 `Cupertino`입니다.** HIG(Human Interface Guidelines)는 지침 문서이지 디자인 시스템의 이름이 아닙니다. Apple은 자사 디자인 언어에 공개된 제품명을 붙이지 않으므로, 크로스플랫폼 툴킷에서 Apple 스타일 위젯 집합을 가리키는 관례적 이름인 `Cupertino`를 씁니다.

**Cupertino가 그리는 것은 평면 어휘입니다.** 회색 그룹 배경 위의 흰 삽입 목록, 앞쪽 텍스트에서 들여쓴 머리카락 구분선, 오른쪽 꺾쇠, 큰 제목, 얇은 경계선의 하단 탭 바, `#007AFF` 파랑. `docs/references/design-systems/cupertino/`의 두 그림이 사양입니다. 이것은 폐기된 룩이 아니라 크로스플랫폼 앱이 "iOS처럼 보이게" 할 때 실제로 고르는 어휘이며, Flutter의 `cupertino` 위젯 집합과 `compose-cupertino`가 그리는 것과 같습니다.

**Liquid Glass는 별개의 시스템이고, 태그 7입니다**(14.1-4, INTENT D13). macOS 26과 iOS 26부터 Apple이 쓰는 언어이며, Cupertino를 대체하는 대신 그 옆에 놓입니다. 표현해야 하는 것은 다음과 같습니다.

- **재질(material)**: 컨트롤과 표면이 뒤 배경을 비춥니다. 불투명 채움이 아니라 반투명 레이어와 흐림입니다.
- **가장자리 하이라이트**: 광원을 받은 유리처럼 테두리 상단이 밝고 하단이 어둡습니다. 단색 1px 테두리와는 다릅니다.
- **동심 곡률**: 안쪽 요소의 모서리 반경이 바깥 컨테이너와 동심을 이루도록 계산됩니다. 고정된 반경 값 하나로는 표현되지 않습니다.
- **깊이**: 그림자보다 레이어의 겹침과 굴절로 깊이를 나타냅니다.

- 수용 기준
  1. `DesignSystem::LiquidGlass`로 그린 화면이 재질, 가장자리 하이라이트, 동심 곡률에서 Material 3 및 Fluent와 눈으로 구분되고, 같은 화면을 `DesignSystem::Cupertino`로 그린 것과도 구분됩니다.
  2. 배경이 바뀌면 그 위의 컨트롤 색이 따라 바뀝니다. 고정 색을 칠하고 끝내지 않습니다.
  3. 흐림을 지원하지 않는 환경에서도 읽을 수 있는 대체 표현이 있습니다(대비를 지키는 불투명 재질).
  4. 접근성 설정의 투명도 감소를 존중합니다.

**Renderer 구현 제약 (조사 완료, 2026-09-21)**

Compose Multiplatform은 Liquid Glass를 그릴 수 없습니다. JetBrains가 명시합니다([ios-liquid-glass](https://kotlinlang.org/docs/multiplatform/ios-liquid-glass.html)). 효과는 **시스템이** 네이티브 SwiftUI `TabView`, `NavigationStack`, 툴바 API를 통해 그리며, Compose 앱이 채택하려면 Compose 콘텐츠를 **네이티브 SwiftUI 셸로 감싸야** 합니다. iOS 26 + Xcode 26 전용이고, Compose 쪽 API는 없습니다. 이 문서는 iOS만 다루므로 데스크톱에 대해서는 아무 말도 하지 않습니다.

따라서 요구사항을 둘로 나눕니다. 경계는 **흐리게 할 대상이 우리가 그린 것이냐**입니다.

1. **우리가 그릴 수 있는 것 (1.0 범위).** 뒤에 있는 것이 우리 앱 콘텐츠인 경우입니다. 동심 곡률, 가장자리 하이라이트(상단 밝고 하단 어두움), 레이어 겹침으로 표현하는 깊이, 앱 콘텐츠 위의 반투명 컨트롤 표면, 그리고 우리가 그린 콘텐츠에 대한 Compose 흐림. 이것들은 흉내가 아니라 실제 구현이며, iOS 26 화면처럼 보이게 하는 요소의 대부분입니다.
2. **창 뒤의 시스템 배경을 비추는 재질.** macOS에서는 `NSVisualEffectView`가 필요하고 그것은 Compose 표면 바깥의 플랫폼 경로입니다. 우리가 `NSApplication`을 직접 만들므로(INTENT D9-macOS) 그 경로에 닿을 수 있고, 닿기로 했습니다. FR-29입니다. "이론적으로 접근 가능하나 1.0 범위 밖"이라고 적어 두었던 것은 할 수 없다는 판단이 아니라 하지 않겠다는 판단이었고, 그것을 요구사항으로 정할 근거가 없었습니다. iOS에서 진짜 Liquid Glass는 SwiftUI 셸의 내비게이션 크롬에만 적용되며, 그 크롬은 Rust가 작성하는 UI가 아닙니다.

수용 기준 2의 "배경"은 **컨트롤 뒤의 앱 콘텐츠**를 뜻합니다. 창 뒤의 바탕화면이 아닙니다.

**흉내만 낸 반투명으로 "구현했다"고 표시하지 않습니다.** 1번 항목은 실제로 그리는 것이므로 이 규칙에 걸리지 않지만, 2번을 했다고 주장해서는 안 됩니다.

#### 14.1-5 포커스를 잃은 창의 유리는 유리가 아닙니다 (`Agreed`)

macOS에서 창이 키를 잃으면 그 창의 재질은 납작해집니다. 비침이 사라지고 그림자가 옅어지거나 없어지며, 뒤에 있던 것이 더 이상 비쳐 오지 않습니다. 여러 창을 띄워 둔 화면에서 **어느 창이 지금 내 것인지**를 말하는 것이 이 차이이고, 시스템의 재질은 전부 이렇게 동작합니다. 포커스를 잃고도 계속 비치고 계속 떠 있는 창은 그 화면에서 유일하게 그러지 않는 창이 됩니다.

- **이미 있는 대체 경로를 그대로 씁니다.** 투명도를 줄여 달라는 설정과 블러를 쓸 수 없는 환경이 이미 불투명 대체로 내려가고 그리기 비용까지 함께 사라지는 길을 갖고 있습니다(14.1-2). 포커스를 잃은 창은 세 번째 조건이고, 답은 같습니다: 불투명 대체를 칠하고, 배경을 블러하지 않으며, 떠 있는 표면의 그림자를 그리지 않습니다.
- **그래서 비용도 같이 사라집니다.** 가려져 있거나 쓰지 않는 창이 매 프레임 블러 패스를 도는 것은 그 자체로 잘못입니다.
- **창이 있는 플랫폼의 이야기입니다.** iOS와 Android와 브라우저에는 키 창이라는 개념이 없고, 그곳에서는 항상 활성으로 답합니다.
- **Apple 계열만의 관습이 아닙니다.** Windows와 Linux의 창도 비활성일 때 캡션과 재질이 가라앉습니다. 규칙은 재질을 쓰는 모든 시스템에 적용되고, 각 시스템이 자기 불투명 대체로 내려갑니다.

수용 기준:

1. 유리를 쓴 창이 키를 잃으면 그 창의 유리 표면이 불투명 대체로 그려지고, 떠 있는 표면의 그림자가 사라집니다.
2. 키를 되찾으면 둘 다 돌아옵니다.
3. 비활성인 동안 블러 패스가 돌지 않습니다.
4. 창이 없는 플랫폼에서는 이 조건이 항상 활성이고, 그곳의 그림은 이 변경 전과 같습니다.

#### 14.1-3 Liquid Glass는 일곱 번째 디자인 시스템입니다

와이어 태그는 **`LiquidGlass = 7`**입니다. 참조 문서(`docs/references/design-systems/README.md`)가 Liquid Glass를 세 번째로 세지만 태그는 추가만 허용되므로(20.1) Deepin 다음에 붙습니다. 목록의 순서와 태그 번호는 서로 다른 것입니다.

**`adaptive`의 macOS와 iOS 자리는 Liquid Glass입니다**(INTENT D13). `adaptive`가 약속하는 것은 "앱이 고르지 않고 기계가 실제로 쓰는 것을 따른다"이고, macOS 26과 iOS 26의 기계가 쓰는 것은 Liquid Glass입니다. Cupertino는 사라지지 않고, 이름을 대고 고릅니다.

```rust
LaunchBuilder::new().with_theme(Theme::unified(DesignSystem::Cupertino)).launch(app);
```

샘플에서는 `DXC_DESIGN=liquidglass`(또는 `liquid-glass`)로 고릅니다(14.3).

#### 14.1-4 유리가 붙는 자리는 창 크기 클래스가 정합니다

macOS 26과 iOS 26은 같은 재질을 다른 범위에 씁니다. macOS는 크롬(사이드바, 툴바, 타이틀바 영역)만 유리이고 그 아래 문서 콘텐츠는 불투명합니다. iOS는 떠 있는 컨트롤 표면까지 유리입니다. **끝에서 끝까지 유리인 창은 두 쪽 모두에서 틀립니다.**

그래서 컴포넌트 규칙이 FR-20의 창 크기 클래스를 읽습니다.

| 크기 클래스 | 유리로 그리는 `ContainerRole` | 불투명으로 그리는 역할 |
|---|---|---|
| Compact | `TopAppBar`, `Menu`, `Dialog`, `Tooltip`, `Card`, `Surface` | 없음 |
| Medium, Expanded | `TopAppBar`, `Menu`, `Dialog`, `Tooltip` | `Card`, `Surface` |

크기 클래스는 Renderer가 이미 측정하는 값이므로(FR-20) 새 경계도 새 속성도 필요하지 않습니다. Host는 여전히 역할만 보냅니다.

**페이지 색은 Apple이 두 번 규정한 유일한 역할입니다.** iOS의 그룹 배경은 다크에서 순수한 검정이고 폰에서는 그것이 맞습니다. 화면이 거의 전부 콘텐츠이고 패널이 그 검정 위에 놓입니다. macOS 창은 검정이었던 적이 없습니다. 데스크톱 창을 검정으로 칠하면 `0x1c1c1e` 패널이 페이지에서 두 단계밖에 떨어지지 않아 패널이 패널로 읽히지 않고, 창이 문서가 아니라 동영상 플레이어처럼 보입니다.

그래서 다크 모드에서 `Background`만 크기 클래스에 따라 달라집니다. Compact는 검정, Medium과 Expanded는 시스템 그레이 중 가장 어두운 색입니다. 라이트 모드에는 이 선택이 필요 없습니다. 토큰 테이블은 역할당 값 하나만 담을 수 있으므로 Apple 자신의 두 값 중 하나를 고르는 일은 컴포넌트 규칙이 합니다(INTENT D13-2). **이것은 디자인 시스템이 임의로 색을 갈아끼우는 경로가 아닙니다.** 플랫폼 벤더가 같은 역할에 두 값을 규정한 경우에만 쓰며, 그 밖의 것은 전부 생성된 테이블이 답합니다.

**타이틀바 영역은 상단 바의 일부입니다.** macOS 26에서 타이틀바 영역과 툴바는 하나의 유리이며 그 사이에 경계가 없습니다. 창 맨 위에 페이지 색 띠를 남기고 그 아래부터 바를 그리면 유리가 아무리 정확해도 macOS 26으로 보이지 않습니다. 이것은 크롬이 어디까지인지의 문제이므로 FR-19.2에서 규정합니다.

- 수용 기준
  5. 폭 480dp 창에서 카드와 표면이 반투명하게 그려지고, 폭 1180dp 창에서 같은 노드가 불투명하게 그려집니다. 두 폭 모두에서 상단 바는 반투명입니다.
  6. 불투명 대체(14.1-2 수용 기준 3)는 본문 텍스트 기준 WCAG 2.2 AA(4.5:1)를 콘텐츠 색에 대해 만족하며, 그 계산이 단위 테스트로 검증됩니다.
  7. 투명도 감소가 켜지면 흐림 패스 자체가 사라집니다. 보이지 않는 흐림을 계속 그리지 않습니다.
  8. 다크 모드에서 폭 480dp 창의 페이지는 순수한 검정이고, 폭 1180dp 창의 페이지는 그보다 밝으며 그 위의 패널보다도 밝습니다. `Background` 외의 어떤 역할도, 그리고 라이트 모드의 어떤 역할도 폭에 따라 달라지지 않습니다.
  9. `Tonal` 버튼이 페이지 위, 패널 위, 바 위 어디에 놓여도 배경과 최소 6/255 떨어집니다. 저장된 회색 하나로는 이것을 약속할 수 없으므로, 반투명한 칠입니다. 칠은 강조색을 낮은 불투명도로 깐 것이며, 반투명이라서 같은 버튼이 세 배경 모두에서 보입니다. 처음에는 Apple의 fill 색처럼 라이트에서 검정, 다크에서 흰색이었으나, 그 회색 캡슐이 비활성 버튼으로 읽혀서 강조색으로 바꾸었습니다(`[leader, 2026-11-22]`, `fr14_1_2_a_tinted_button_is_tinted_with_the_accent`). 강조색이 없는 회색 채움은 22.2의 `Neutral`이 맡습니다.

#### 14.2 컴포넌트 변형
컴포넌트 규칙이 붙는 자리는 변형(variant) 속성입니다. 값은 디자인 시스템 중립 이름입니다.
- `Button.variant`: `Filled | Tonal | Outlined | Text | Operator | Neutral | NeutralSecondary`. `Operator`는 FR-22.2의 계산기 연산자, `Neutral`과 `NeutralSecondary`는 강조색이 없는 채운 버튼 두 단계입니다(FR-22.2, 이슈 #600).
  - Material 3: Filled/Tonal/Outlined/Text 버튼, 큰 곡률, 리플.
  - Cupertino: Filled은 강조 버튼(연속 곡률, 그림자 없음), Tonal은 회색 배경, Text는 내용 색만 쓰는 plain 버튼. 리플 대신 하이라이트.
  - Liquid Glass: 모든 크기에서 캡슐입니다. Filled은 강조색 채움, Tonal은 강조색을 낮은 불투명도로 깐 반투명한 칠(`[leader, 2026-11-22]`)이라 페이지 위에서도 바 위에서도 배경과 떨어져 보이고, Outlined는 유리 테두리, Text는 내용 색만 씁니다.
  - Fluent: Accent/Standard/Standard+stroke/Subtle, 4dp 곡률, 위쪽 밝은 테두리.
- 같은 rsx 코드가 시스템에 따라 다른 모양으로 그려지는 것이 정상 동작입니다.

#### 14.3 두 가지 테마 모드
애플리케이션이 **명시적으로** 고릅니다.

```rust
// 모든 플랫폼에서 같은 디자인 시스템
LaunchBuilder::new().with_theme(Theme::unified(DesignSystem::Material3)).launch(app);
// 호스트 플랫폼을 따라감. 대응이 없는 플랫폼에서 쓸 시스템을 반드시 함께 지정합니다
LaunchBuilder::new().with_theme(Theme::adaptive(DesignSystem::Material3)).launch(app);
```

- **기본값은 `Theme::adaptive(DesignSystem::Material3)`입니다.** `with_theme`을 부르지 않으면 호스트 플랫폼을 따라갑니다.
- 이 값은 원래 `unified(Material3)`였습니다. 기본값이 플랫폼마다 다르게 보이는 것이 예측 가능성을 해친다고 봤기 때문입니다. 실제로 써 보니 판단이 틀렸습니다. macOS에서 아무 설정 없이 실행하면 Material 3 화면이 나오는데, 네이티브 데스크톱 UI를 표방하는 툴킷의 첫인상으로 맞지 않고, 무엇보다 **플랫폼 적응이 동작하는지 확인할 방법이 기본 경로에 없었습니다.** 깨져 있어도 알 수 없는 기본값은 예측 가능성이 아닙니다.
- 플랫폼과 무관하게 같은 화면을 원하면 `Theme::unified(...)`를 명시합니다. 한 줄이고, 그렇게 쓰는 쪽이 의도를 드러냅니다.
- `Theme::adaptive`는 fallback 인자가 **필수**입니다. 그래서 adaptive에 "대응이 애매한 플랫폼"이 남지 않습니다. 기본값의 fallback은 Material 3입니다.

| 플랫폼 | `adaptive`가 고르는 시스템 |
|---|---|
| Android | Material 3 |
| macOS, iOS | Liquid Glass |
| Windows | WinUI/Fluent 2 |
| Linux (GNOME) | GNOME 50 |
| Linux (KDE) | KDE Breeze |
| Linux (그 외, 판별 불가) | Deepin |
| Web | WinUI/Fluent 2 (설정으로 Material 3로 교체 가능) |

- **Linux 데스크톱 환경 판별**: `XDG_CURRENT_DESKTOP`을 먼저 보고, 비어 있으면 `DESKTOP_SESSION`을 봅니다. 값에 `GNOME`이 포함되면 GNOME 50, `KDE`면 Breeze, 그 외와 판별 실패는 Deepin입니다. 판별 결과는 시작 시 한 번만 읽습니다.
- **Web에 플랫폼 룩은 없습니다.** 브라우저는 자기 디자인 언어를 갖지 않으므로 `adaptive`에서도 선택은 임의입니다. 기본을 Fluent 2로 두되, 앱이 설정으로 Material 3를 고를 수 있습니다. 문서에서는 Web에 대해 `unified`를 명시하는 것을 권장합니다.
- 위 표가 적용됩니다. `fallback` 인자는 자기 디자인 언어가 없는 플랫폼(판별 불가 포함)이 쓰므로 여전히 필수입니다.
- **GNOME 50 주의**: 버전을 명시한 것은 GNOME의 디자인 언어가 릴리스마다 바뀌기 때문입니다. 참조한 문서와 버전은 토큰 테이블의 `reference` 문자열에 남아 있습니다.
- **Deepin 주의**: 토큰값과 스타일 규칙만 참조합니다. 아이콘 세트와 전용 폰트는 별도 라이선스가 걸리므로 가져다 쓰지 않습니다.
- **Cupertino는 표에 없습니다.** `adaptive`가 고르지 않습니다(14.1-3). macOS와 iOS 자리는 Liquid Glass이고, Cupertino는 `unified`로 이름을 대고 고릅니다. 두 언어 모두 그 플랫폼의 것이며, 이름을 대지 않았을 때 나오는 쪽이 그 기계가 지금 쓰는 언어여야 합니다.
- **`DXC_DESIGN`으로 샘플의 시스템을 고릅니다.** 값은 `material3`, `cupertino`, `fluent`, `gnome`, `breeze`, `deepin`, `liquidglass`(`liquid-glass`도 같음)이고, 그 밖의 값과 설정하지 않음은 `adaptive`입니다. `DXC_SCHEME`은 같은 이유로 `light`와 `dark`를 받습니다. 한 대의 기계에서 일곱 시스템을 전부 눈으로 확인할 방법이 기본 경로에 없으면 여섯은 보이지 않은 채 남습니다.
- 명암(`ColorScheme`)은 `Light | Dark | FollowSystem`이고 기본은 `FollowSystem`입니다. 시스템 설정 변화는 Renderer가 먼저 알고 스스로 반영합니다. Host는 관여하지 않습니다(D5).
- **`Theme::unified`은 명암을 고정하지 않습니다.** `unified`가 말하는 축은 "어느 디자인 시스템인가" 하나이고, 명암은 별개의 축입니다. 디자인이 라이트나 다크 한쪽으로 정해져 있는 앱은 `.with_color_scheme(...)`으로 그렇게 말합니다. 한 줄 더 쓰는 쪽을 고른 이유는 셋입니다.
  1. `unified`가 명암까지 고정하면, 디자인 시스템 하나만 원했던 앱이 독자의 다크 모드 설정까지 같이 잃습니다. 이름이 약속한 적 없는 일이고, 접근성 후퇴입니다.
  2. `adaptive`와 `unified`의 차이는 `adaptive` 플래그 하나여야 합니다. 두 생성자를 나란히 읽는 사람은 그 하나만 다르다고 읽고, 실제로 두 번째 축에서도 달라지면 틀리게 읽습니다.
  3. `unified`가 고정할 수 있는 옳은 값이 없습니다. 라이트로 읽히도록 만든 디자인은 `Light`라고 말하면 되고, 독자의 설정을 따르려는 앱은 아무 말도 하지 않으면 됩니다. 고정해 버리면 두 번째가 사라지고, 그것을 되돌리는 `.follow_system()`을 더하는 것은 `.with_color_scheme(Light)` 한 줄보다 큰 API입니다.
- **참조 디자인이 한쪽으로 정해진 샘플은 그 한쪽을 명시합니다.** 통합 샘플 일곱 개가 여기 걸립니다. 참조 그림이 라이트 iOS 디자인인데 기계가 다크로 설정되어 있으면 일곱 개 전부 검게 떠서, 참조와 비교할 수 있는 화면이 한 장도 나오지 않습니다. 어느 쪽인지는 참조 그림이 정하며, `docs/references/design-systems/README.md`의 "Unified Examples" 각 항목에 적혀 있습니다.
- **`demo_theme_for(theme)`은 샘플이 자기 테마를 가진 채로 `DXC_DESIGN`/`DXC_SCHEME`을 받는 경로입니다.** 변수가 이름을 댄 축만 덮어쓰므로, Liquid Glass를 보자고 해도 그 디자인이 그려진 명암은 그대로 남습니다.

#### 14.4 해석 위치: Renderer
**토큰 해석과 컴포넌트 규칙은 Renderer가 수행합니다.** Host는 역할과 선택만 보냅니다.

근거:
- **PR-3/NFR-9(프레임 예산).** Host는 Renderer UI 스레드에서 돌기 때문에 Host의 작업이 그대로 프레임 예산(§5.1, 상호작용당 ≤ 0.5ms)에서 빠집니다. Host가 토큰을 푼다면 다크모드 전환이나 플랫폼 테마 변경이 트리 전체에 대한 `SetProp` 재전송(O(노드 수))이 됩니다. Renderer가 풀면 같은 변경이 `SetTheme` 1건이고, 나머지는 Compose의 `CompositionLocal` 무효화로 끝납니다.
- **PR-1(동기 경계).** 시스템 명암 전환과 플랫폼 식별은 Renderer 쪽 정보입니다. Host가 해석하려면 Renderer→Host 질의가 필요한데, 경계는 동기 단방향 호출 모델이라 질의를 추가하면 PR-2의 표면이 늘어납니다.
- **D5.** 테마는 UI 로컬 상태입니다. 스크롤 위치·포커스와 같은 부류입니다.
- 비용: Host 쪽 단위 테스트는 "어떤 역할을 보냈는가"까지만 검증할 수 있고, 실제 색·치수는 Renderer 테스트에서 검증합니다. 이 분리를 받아들입니다.

**토큰 테이블의 저작 위치는 Rust이고, 실행 위치는 Renderer입니다.** `ColorRole` 23개(13.1-3이 들어오면 45개) × 2개 명암, 9단 `TypeRole`, `ShapeRole`/`SpaceRole` 치수 같은 값 표는 Rust 스키마에 데이터로 두고, FR-7 코드젠이 `Protocol.gen.kt`에 Kotlin `object`로 내보냅니다. 근거:
- D6(단일 소스는 Rust)를 토큰에도 그대로 적용합니다. Kotlin에 손으로 적으면 세 시스템 × 7개 표가 검증되지 않은 채 남습니다.
- 값 표는 Rust 테스트로 검증할 수 있습니다(대비비, 사다리 단조성, 표가 비어 있지 않은지). 14.4가 포기한 것은 "화면에 그려진 결과"이지 "표의 내용"이 아닙니다.
- 경계는 그대로입니다. 표는 **빌드 시점에** Renderer 바이너리로 들어가고, 런타임에 경계를 넘지 않습니다. 13.7의 "Host가 보내는 토큰 테이블"은 여전히 금지입니다.
- Renderer 구현자가 채우는 것은 값이 아니라 **적용 규칙**(14.6의 5·6·7번과 `CompositionLocal` 배선)입니다.

#### 14.5 와이어 추가분
- Mutation `SetTheme { design_system: u16, fallback: u16, color_scheme: u16, adaptive: u16 }`: **명령 태그 9**, 레코드 길이 12바이트(`tag`, `len`, 뒤이어 u16 4개). 루트(`node_id` 없음)에 적용합니다. `adaptive`는 0 또는 1입니다. Host는 초기 배치의 첫 레코드로 1회 보내고, 앱이 테마를 바꿀 때만 다시 보냅니다.
- `DesignSystem` 태그: `Material3 = 1`, `Cupertino = 2`, `Fluent = 3`, `Gnome = 4`, `Breeze = 5`, `Deepin = 6`, `LiquidGlass = 7`. 태그 값은 바뀌지 않고 추가만 합니다. `Cupertino`의 이전 이름은 `AppleHig`였습니다.
- `ColorScheme` 태그: `Light = 1`, `Dark = 2`, `FollowSystem = 3`.
- 수용 기준: `Theme::unified(...)`로 띄운 앱의 첫 배치 첫 레코드가 `SetTheme`이고 `adaptive = false`입니다. `Theme::adaptive(...)`이면 `adaptive = true`이며 `fallback`이 인자로 준 시스템입니다.
- 수용 기준: `Theme::unified(X)`의 `color_scheme`은 `FollowSystem`입니다. 통합 샘플 일곱 개는 각자 `.with_color_scheme(...)`으로 참조 그림의 명암을 명시하며, 그 값이 `SetTheme` 레코드에 실립니다.

#### 14.6 Renderer 구현자가 채워야 할 표
디자인 시스템마다 아래 8개가 필요합니다. 채워지면 위젯 코드는 건드리지 않습니다.

1~4번은 14.4에 따라 Rust 스키마에서 코드젠으로 생성되어 `Protocol.gen.kt`의 `DesignTokens`에 이미 들어 있습니다. Renderer 구현자는 **5~8번과, 1~4번을 Compose에 배선하는 일**을 맡습니다.
1. `ColorRole` 23개(13.1-3이 들어오면 45개) × {Light, Dark} 색값
2. `TypeRole` 9개 → 크기/굵기/행간/자간/폰트
3. `ShapeRole` 6개 → 곡률(HIG는 연속 곡률)
4. `SpaceRole` 7개 → dp
5. `Modifier::Elevation(dp)` → 그림자/톤/스트로크 렌더링 규칙
6. `ButtonVariant` 4개 → 배경·전경·테두리·눌림 표현
7. 모션: 상태 전환 duration과 easing
8. 입력 필드의 틀(14.7)

#### 14.7 입력 필드의 틀 (`Done`)

`TextField`는 지금까지 아무 틀 없이 그려졌습니다. 배경도, 테두리도, 안쪽 여백도, 포커스 표시도 없는 맨 편집 영역 하나입니다. 그래서 여섯 시스템의 입력 필드가 전부 똑같이 보였고, 틀을 원하는 화면은 `Background`와 `Border`와 `PaddingRole`을 직접 붙여 왔습니다. 둘 다 14.1에 어긋납니다.

필드의 틀은 여섯 시스템이 가장 눈에 띄게 갈라지는 자리입니다. Material 3는 채운 상자에 밑줄을 긋고 포커스에서 밑줄이 두꺼워집니다. Cupertino는 둥근 사각형에 옅은 채움이고 테두리를 거의 쓰지 않습니다. Fluent 2는 사각형에 가까운 상자에 아래쪽 강조선을 두고 그 선만 포커스에서 굵어집니다. Adwaita는 6px 둥근 채움에 포커스에서 강조색 테두리가 생깁니다. Breeze는 한 겹 하이라이트 테두리로 포커스를 표시합니다. Deepin은 큰 반경의 채움에 테두리 없이 포커스에서만 선이 나타납니다. 그것을 Host가 칠한다는 것은 디자인 시스템이 정할 것을 애플리케이션이 정하고 있다는 뜻입니다.

- **위젯은 역할만 내보냅니다**(14.1). 애플리케이션은 필드가 있다고 말할 뿐이고, 틀은 디자인 시스템이 그립니다. 모든 위젯이 공통으로 갖는 Modifier(배경·테두리·반경·여백)는 `TextField`에도 그대로 남지만 그것은 어느 위젯에나 있는 탈출구이지 필드의 틀을 그리는 수단이 아닙니다. `Button`이 공통 Modifier를 가지면서도 자기 컨테이너를 스스로 그리는 것과 같습니다. 포커스 표시를 지정하는 속성은 두지 않습니다.
- **Renderer 쪽 확장은 `ComponentRules`에 `field()` 하나를 더하는 것으로 끝납니다.** 일곱 번째 디자인 시스템은 여전히 구현 하나입니다.
- **포커스는 Renderer의 상태입니다**(D5). 포커스가 들고 나면서 틀이 바뀌는 것은 경계를 넘지 않고, Host는 그 전환을 알지 못합니다.
- 규칙이 답하는 값: 채움색, 포커스 시 채움색, 테두리색과 두께, 포커스 시 테두리색과 두께, 밑줄만 그리는지, 모서리, 안쪽 여백, 커서색, 최소 높이.
- **한 줄짜리 필드와 여러 줄짜리 필드는 따로 묻습니다.** 알약 모양은 한 줄의 모양입니다. 같은 반경을 글이 여러 줄 들어찬 편집 영역에 그대로 쓰면 모서리끼리 만나 타원이 되고, 그 안의 글은 잘려 나갑니다. 그래서 규칙은 필드가 한 줄인지 여러 줄인지를 인자로 받고, 큰 반경을 쓰는 시스템만 답을 달리합니다. 애플리케이션은 여전히 `multiline`만 말하고 모서리는 말하지 않습니다.
- 수용 기준
  1. Modifier를 하나도 붙이지 않은 `TextField`가 여섯 시스템에서 서로 다른 틀로 그려지고, 어느 것도 틀 없는 맨 편집 영역이 아닙니다.
  2. 필드에 포커스가 들어가면 그 시스템이 정한 대로 틀이 바뀝니다.
  3. 같은 `TextField` 선언이 디자인 시스템을 바꾸면 다른 모양이 됩니다.
  4. 여러 줄 필드의 모서리 반경은 그 필드의 높이 절반보다 작습니다. 어느 시스템에서도 편집 영역이 타원으로 그려지지 않습니다.

#### 14.8 값의 근거는 참조 이미지입니다 (수동 검사)

번호가 14.7이었습니다. 입력 필드 항목이 이미 14.7이므로 14.8로 옮깁니다. 내용은 그대로입니다.

`docs/references/design-systems/README.md`가 일곱 시스템의 참조 이미지를 모아 둡니다. **토큰 값과 컴포넌트 규칙은 그 그림에서 읽어 옵니다**(INTENT D14). 기억으로 쓴 값은 값이 아니라 추측입니다. 예외는 하나입니다. 공개된 코드 배색이 없는 Material 3과 Deepin의 코드 색 역할은 그 시스템의 기반 색 역할에서 13.1-3의 규칙으로 유도하고, 대조는 그 기반 역할에 대해 합니다.

자동화된 검사가 물을 수 있는 것은 "두 시스템이 서로 다른가"와 "대비가 충분한가"까지입니다. "이 시스템이 자기 자신처럼 보이는가"는 물을 수 없습니다. 그래서 다음은 **수동 검사**입니다.

1. `DXC_SCREENSHOT_DIR=<디렉터리> ./kotlin test -p jvm`으로 일곱 시스템 × 두 명암의 쇼케이스를 받습니다.
2. 각 이미지를 해당 시스템의 참조 이미지와 나란히 놓고, 버튼·카드·입력 필드·목록 행·상단 바·대화상자·메뉴·내비게이션·시트·메시지·선택 컨트롤을 하나씩 대조합니다.
3. 값을 바꾸는 변경은 **어느 그림의 무엇을 보고 바꿨는지** 커밋 본문에 적습니다.

- 수용 기준: 일곱 시스템 각각에 대해 참조 이미지와의 대조 결과가 기록되어 있고, 다른 점은 고쳐졌거나 왜 남겨 두는지가 적혀 있습니다.

##### 14.8-1 1차 대조 기록 (코드 기준, 화면 미확인)

아래는 참조 이미지와 **코드**를 대조한 결과입니다. 스크린샷 대조는 아직 하지 않았으므로 이 표는 14.8 수용 기준의 절반이고, 나머지 절반은 렌더러 빌드로 찍은 이미지와의 대조입니다.

| 시스템 | 참조가 보여주는 것 | 고친 것 | 남겨 둔 것 |
|---|---|---|---|
| Material 3 Expressive | 캡슐 버튼, 28 반경 카드, 캡슐 내비 표시, 굵고 둥근 탭 표시, 고채도 보라 | 모양 사다리를 Expressive로(Small 12, Medium 16, Large 28), 메뉴 Small, 탭 표시 4dp 캡슐 | 팔레트. 참조의 보라는 baseline 토널 팔레트와 같은 계열입니다. 이어진 버튼 그룹과 물결 진행 표시는 위젯 어휘에 없습니다 |
| Cupertino | 회색 그룹 배경 위 흰 삽입 목록, 앞쪽에서 들여쓴 머리카락 구분선, 오른쪽 꺾쇠, 굵은 큰 제목, 얇은 경계선 하단 탭 바, `#007AFF` | 큰 제목을 굵게(700) | 나머지 값. 팔레트와 컨트롤은 이미 참조와 맞습니다 |
| Liquid Glass | 반투명 유리 크롬, 모든 크기에서 캡슐, 동심 곡률, 캡슐 입력 필드, 초록 스위치, 떠 있는 상단 캡슐, 큰 창 반경, 신호등이 크롬 위에 직접 | 시스템 전체를 새로 만듦(태그 7). 재질·대비 대체·동심 모양은 이전 브랜치에서 가져옴 | 창 뒤 바탕화면 샘플링. Compose가 할 수 없습니다(14.1-2) |
| Fluent 2 | 작은 반경(버튼 4, 카드 8), 위쪽 밝은 테두리, 왼쪽 가장자리 강조 막대, 46×32 캡션 버튼, 닫기 호버 `#C42B1C` | 캡션 규칙 추가 | 토큰. 참조와 이미 맞습니다 |
| GNOME 50 | 가운데 제목, 오른쪽 회색 원형 창 버튼, 박스 목록 12 반경, 창 15 반경, 버튼 6 | 모양 사다리를 libadwaita의 이름 있는 값으로(6/12/15), 캡션 규칙 추가 | 팔레트와 컨트롤. libadwaita 이름 색과 GTK 스위치 치수를 이미 씁니다 |
| Breeze | 거의 각진 모서리, 가운데 제목, 오른쪽 작은 창 버튼, 연한 파랑 선택 행, `#3DAEE9` | 캡션 규칙 추가 | 팔레트와 모양. Breeze 이름 색을 이미 씁니다. 다크 창 색은 참조에서 정확한 단계를 읽을 수 없어 그대로 둡니다 |
| Deepin | 중립 회색(따뜻하지 않음), 흰 창에 회색 사이드바, 큰 창 반경, 강조 파랑 선택 행, 오른쪽 맨 글리프 창 버튼 | 팔레트 전체를 중립으로, 페이지를 흰색으로 패널을 회색 우물로, Medium 반경 10으로, 캡션 규칙 추가 | 두 번째 강조색(amber). Deepin 자체 읽기 화면의 두 번째 계열에서 읽었습니다 |

**상단 바의 제목 정렬(2026-09-22 구현).** GNOME과 Breeze와 Deepin은 창 제목을 가운데에 두고 나머지는 앞쪽에 둡니다. `CaptionStyle.titleAlignment`가 그 값을 담고 있었지만 아무도 읽지 않았습니다. `TopAppBar`의 자식이 Host가 보낸 임의의 트리여서 어느 것이 "제목"인지 렌더러가 집어낼 수 없었기 때문입니다.

`TopAppBar`가 `title`을 속성으로 받습니다. 자식이 아니라 속성인 이유가 그것입니다. 새 위젯도 새 이벤트도 없고, 이미 있는 `PropertyKind::Text`를 바가 마저 받는 것뿐입니다.

- **가운데 정렬은 바의 다른 자식들 사이가 아니라 창을 기준으로 합니다.** 옆에 버튼이 붙을 때마다 제목이 밀린다면 그것은 창 제목을 가운데 둔 것이 아닙니다.
- 수용 기준: GNOME에서 제목의 중심이 바의 중심과 일치합니다(`fr15_2_a_bar_centres_its_title_where_the_design_system_asks`). **(통과)**
- 수용 기준: Material 3에서 제목이 바의 다른 자식보다 앞에 섭니다(`fr15_2_a_bar_leads_with_its_title_where_the_design_system_asks`). **(통과)**

**상단 바의 구분선 제어(2026-11-14 구현, 이슈 #541).** 디자인 시스템 규칙이 `ContainerRole.TopAppBar`에 정한 구분선(`separator`: Cupertino의 `OutlineVariant`, Fluent의 스트로크, GNOME의 하이라인 등)을 Host가 끌 수 없었습니다. 배경색을 페이지 색으로 바꾼 통일 샘플(statistics 등)에서 상단 바의 하이라인이 남아 창 상단에 원치 않는 가로선이 그어졌습니다.

`TopAppBar`가 `separator`(`Separator=208`, 불리언) 속성을 받습니다. 빌더는 `hairline(bool)`과 `separator(bool)`를 제공합니다.

- 속성이 `false`로 지정되면 디자인 시스템의 구분선을 그리지 않습니다.
- 속성이 `true`로 지정되면 디자인 시스템의 구분선(정의되지 않은 시스템은 테마의 `OutlineVariant`)을 그립니다.
- 속성이 지정되지 않았을 때(`null`), `TopAppBar`가 자체 `Border` 또는 `BorderEach` 수식어를 가지고 있으면 기본 구분선을 생략하고, 그렇지 않으면 디자인 시스템의 기본 구분선 규칙(`style.separator`)을 따릅니다.
- 수용 기준: Cupertino 테마에서 `TopAppBar`에 `PropertyKind.Separator = false`를 지정하면 구분선을 그리지 않습니다(`fr15_2_topappbar_hairline_false_omits_separator`).
- 수용 기준: Cupertino 테마에서 자체 Border 수식어를 가진 `TopAppBar`는 별도 separator 속성이 없을 때 기본 구분선을 그리지 않습니다(`fr15_2_topappbar_own_border_omits_separator`).
- 수용 기준: `TopAppBar().hairline(false)`가 와이어로 `PropertyKind::Separator` 불리언 `false`를 전달합니다(`fr15_2_topappbar_hairline_travels_on_wire`).

#### 14.9 iOS 26의 네이티브 Liquid Glass 셸 (`Agreed`)

14.1-2는 우리가 그릴 수 있는 것과 그릴 수 없는 것을 갈라 놓고, 그릴 수 없는 쪽(시스템이 탭 바와 내비게이션 바에 입히는 진짜 Liquid Glass)을 1.0 범위 밖에 두었습니다. 이 항목이 그 경계를 iOS에 한해 옮깁니다. **그 크롬을 우리가 그리지 않고 시스템의 것을 세우면 진짜 유리를 받습니다.** 결정과 그 근거는 INTENT D15입니다.

**Host는 아무것도 새로 말하지 않습니다.** 경계에 위젯 태그도, 속성 태그도, 이벤트 태그도 늘지 않습니다. Host가 보내는 것은 FR-21이 정한 `Navigation` 하나 그대로이고, 그것을 무엇으로 그릴지는 이미 Renderer의 판단입니다(FR-21.2). 이 항목은 그 판단지에 선택지 하나를 더합니다.

##### 14.9.1 무엇이 네이티브가 되는가

디자인 시스템이 `Navigation`을 **막대**로 그리기로 답했고(FR-21.2의 기본 대응에서 `Compact`), 플랫폼이 아래 게이트를 통과하며, 해석된 디자인 시스템이 Apple의 것(`Cupertino` 또는 `LiquidGlass`)일 때에만 해당합니다.

**디자인 시스템 조건은 잊어도 되는 것이 아닙니다.** 셸이 세우는 크롬은 Apple이 그리는 Apple의 것입니다. Material 3나 Fluent를 달라고 한 화면 밑에 그것을 놓는 것은 아무도 하지 않은 질문에 답하는 일이고, 하필 답을 반박하기 가장 어려운 플랫폼에서 하는 일입니다. 이 플랫폼에서 아무 말도 하지 않은 애플리케이션은 어차피 Apple의 것을 받습니다(FR-14.3의 adaptive 기본값).

- 목적지 하나가 `UITabBarItem` 하나입니다. 라벨은 `Text`(태그 1), 그림은 `Icon`(태그 60)의 `IconRole`을 SF Symbol 이름으로 옮긴 것입니다.
- 탭 하나가 `UINavigationController`이고, 그 안에는 비어 있고 투명한 화면이 하나 있습니다. 목적지의 라벨이 아래쪽 탭 바에서 탭의 이름이 되고 위쪽 바에서 제목이 됩니다. 시스템이 유리를 입히는 자리가 그 두 바이기 때문입니다.
- 선택된 탭의 화면은 **여전히 Compose가 그립니다.** 바뀌는 것은 두 바뿐이고, `Navigation`의 내용 자식들은 지금과 같은 인터프리터를 지나 같은 트리로 그려집니다.
- 컨트롤러 세 겹의 모양은 취향이 아닙니다. `UITabBarController`는 `addChildViewController`를 "탭을 하나 덧붙여라"로 해석하므로 콘텐츠를 그 자식으로 둘 수 없습니다. 첫 `setViewControllers`가 그것을 다시 떼어 냅니다. 그래서 콘텐츠와 탭 바 컨트롤러는 나란히 **평범한 컨테이너 컨트롤러의 자식**이고, 콘텐츠의 **뷰**만 탭 바 컨트롤러의 뷰 안 맨 아래에 들어갑니다. 유리가 굴절할 것이 그 아래에 있어야 하고, 콘텐츠 영역의 터치가 Compose에 닿아야 하기 때문입니다.
- **아래쪽 막대는 여백으로 밀어내지 않고, 위쪽 제목 바는 밀어냅니다.** 아래는 콘텐츠가 그 밑으로 지나가는 것이 유리의 전제이고, 위는 그 밑에 남은 콘텐츠를 아무도 읽을 수 없습니다. 두 높이는 가정하지 않고 UIKit에서 잽니다. 기기마다 다르고, 홈 인디케이터와 상태 표시줄이 더해집니다.
- iOS 26이 탭 바를 띄워 두고 스크롤에 맞춰 접는 동작(`tabBarMinimizeBehavior`)은 그 속성이 존재할 때에만 켭니다.
- **제목 바는 지금 장식입니다.** 내비게이션 컨트롤러의 컨테이너 뷰는 탭 전체를 덮으므로 터치를 받게 두면 그 아래 콘텐츠로 가야 할 탭을 전부 삼킵니다. 그래서 뷰 전체를 터치 불가로 둡니다. 제목 바에 누를 것이 생기는 순간 이 처리는 바의 사각형에만 `hitTest`로 답하는 뷰로 바뀌어야 하며, 그 자리가 코드에 적혀 있습니다.
- **창의 막대는 트리의 루트인 `Navigation`에게만 줍니다.** 플랫폼의 크롬은 창의 것이고 하나뿐입니다. 화면 일부에 중첩된 `Navigation`이 그것을 가져가면 원래 임자에게서 빼앗는 것이고, 둘이면 번갈아 가집니다. 중첩된 것은 이쪽에서 그린 막대를 그대로 씁니다.

##### 14.9.2 이음매는 공유 인터프리터에 있고, 그것을 채우는 것은 iOS뿐입니다

인터프리터 소스는 데스크톱과 iOS가 같은 파일입니다. 그래서 UIKit을 아는 코드가 그 안에 있을 수 없습니다. 인터프리터에는 **설치되지 않았으면 아무 일도 일어나지 않는 이음매** 하나만 둡니다.

- `Navigation`은 막대를 그리기 직전에 그 이음매에게 목적지 목록과 현재 선택을 건네고 "네가 그렸느냐"고 묻습니다.
- 아무도 설치하지 않았으면 답은 "아니오"이고, 지금과 완전히 같은 Compose 막대가 그려집니다. 데스크톱, Android, 웹, 그리고 iOS 26 미만이 전부 이 경로입니다.
- 답이 "예"이면 `Navigation`은 내용만 그립니다. 막대는 시스템의 것이 이미 화면에 있습니다.

##### 14.9.3 게이트

실행 중인 OS가 iOS 26 이상일 때에만 네이티브 셸을 세웁니다. 판정은 `NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion`이고, 이유는 INTENT D15에 적었습니다.

미만에서는 지금 있는 것을 그대로 씁니다. Cupertino 토큰과 14.1-2의 1번 항목(동심 곡률, 가장자리 하이라이트, 반투명 표면)이 그리는 근사입니다. **그 근사는 없어지지 않습니다.** macOS의 구현이자 iOS 26 미만의 구현으로 남습니다.

##### 14.9.4 수용 기준

1. 이음매에 아무것도 설치되지 않은 상태에서 `Navigation`이 그리는 화면이 이 변경 전과 같습니다. 목적지 수, 선택 표시, 내용 배치가 모두 그대로입니다.
2. 이음매가 "내가 그렸다"고 답하면 Compose 막대가 그려지지 않고, 내용은 그대로 그려집니다.
3. 게이트가 iOS 26 미만에서 거짓, 26 이상에서 참입니다.
3-1. Material 3를 지정한 화면은 iOS 26에서도 이쪽에서 그린 막대를 씁니다. `LiquidGlass`를 지정한 화면은 `Cupertino`와 같이 셸을 받습니다.
4. 네이티브 셸이 서면 창의 루트 뷰 컨트롤러가 `UITabBarController`이고, 그 탭 수가 `NavigationItem` 자식 수와 같으며, 각 탭의 제목이 그 목적지의 `Text`입니다.
5. 시스템 탭 바에서 탭을 고르면 그 목적지의 `OnClick` 핸들러로 `Clicked`가 **정확히 한 번** 갑니다. FR-21.7의 3번과 같은 규약이고, 경계에 새 이벤트가 없습니다.
6. Host가 `SelectedIndex`(태그 42)를 바꾸면 시스템 탭 바의 선택이 따라 움직입니다.
7. `tabBarMinimizeBehavior`를 켜는 코드가 그 속성이 없는 시스템에서 실행되어도 죽지 않습니다.
8. iOS 26 시뮬레이터 스크린샷에서 탭 바가 그 아래 콘텐츠를 비춥니다. **손으로 확인합니다.** 시스템이 그린 유리인지 우리가 그린 근사인지는 픽셀을 세어 가릴 수 있는 것이 아니고, 이 프로젝트에 그 판정을 자동화할 기준 이미지가 없습니다.
9. iOS 18 시뮬레이터에서 같은 화면이 Compose 막대로 뜨고, 어떤 UIKit 셸도 세워지지 않습니다. **손으로 확인합니다.**

##### 14.9.5 지금까지 확인된 것 (2026-09-22)

1번부터 7번까지 통과했습니다. 1번, 2번, 3-1번, 5번, 6번은 `PlatformNavigationShellTest`가 JVM에서, 3번, 4번, 7번은 `LiquidGlassAvailabilityTest`와 `IosNavigationShellTest`가 시뮬레이터에서 확인합니다. 후자는 UIKit이 실제로 만든 것에 대한 단언입니다. 이 기계의 기본 런타임은 iOS 26으로 보고되었고 게이트는 참이었으며, 잰 값은 아래쪽 83pt, 위쪽 54pt였습니다.

**8번과 9번은 아직입니다.** 둘 다 스크린샷이고, 이 작업은 렌더러를 빌드하지 않았습니다. 스크린샷은 CI의 iOS 잡이 찍습니다. 기본 스모크 트리에는 `Navigation`이 없어서 그 화면에는 이 작업의 크롬이 한 조각도 나오지 않으므로, `--navigation`으로 목적지 두 개를 선언한 두 번째 스크린샷을 같이 올립니다.

**자동화할 수 없는 것을 분명히 해 둡니다.** 시스템이 그 막대를 Liquid Glass로 칠했는지는 이 코드가 끝난 뒤 시스템이 내리는 그리기 결정이고, 픽셀을 세어 가릴 수 있는 것이 아닙니다. `tabBarMinimizeBehavior`가 실제로 막대를 접는 것도 스크롤 뷰가 있는 화면에서만 볼 수 있고, 지금 탭 안의 화면은 비어 있습니다.

**알려진 한계 둘.** 잰 높이는 `present`가 불릴 때 갱신되므로 회전만으로는 다시 재지 않습니다. 그리고 창이 넓은 상태로 시작하면(아이패드) 폭이 측정되기 전 첫 컴포지션이 좁은 창으로 잡혀 막대를 한 프레임 세웠다가 내립니다. 둘 다 스스로 복구되지만 기록해 둡니다.

#### 14.10 애플리케이션 색 (`Draft`)

지금 `Theme`은 일곱 디자인 시스템 중 하나와 명암 하나, 그리고 역할별 폰트(FR-23.2)를 고릅니다. **앱이 자기 색을 정할 길이 없습니다.** 색을 칠하는 유일한 방법은 노드마다 `Paint::Literal`을 쓰는 것이고, 리터럴은 디자인 시스템이 영영 보지 못하는 색이라 버튼의 눌림 표현, 비활성 흐림, 유리의 틴트, 다크 모드 전환이 전부 그 색을 모릅니다. 요청한 앱(Ember)은 자기 브랜드 색이 있고, 그 색은 런처와 대화 화면의 모든 버튼과 선택 표시에 나와야 합니다.

코드 색 역할(13.1-3)을 앱이 덮어쓰는 경로도 이 항목입니다.

##### 14.10.1 바꾸는 것은 색 역할의 값이고, 나머지는 디자인 시스템의 것입니다

```rust
const EMBER: Palette = Palette::new()
    .with(ColorRole::Primary, Color::rgb(0xE8590C), Color::rgb(0xFF8A4C))
    .with(ColorRole::OnPrimary, Color::rgb(0xFFFFFF), Color::rgb(0x2B0E00))
    .with(ColorRole::Background, Color::rgb(0xFFFBF8), Color::rgb(0x141110));

LaunchBuilder::new()
    .with_theme(Theme::adaptive(DesignSystem::Material3).with_palette(&EMBER))
    .launch(app);
```

- **앱이 덮어쓰는 단위는 `ColorRole` 하나와 명암 하나입니다.** 값은 `Color`(ARGB 리터럴)입니다. 역할을 다른 역할로 돌리는 것(`Primary`를 `Tertiary`로)이나 브러시(FR-23.1)는 받지 않습니다. Renderer의 규칙은 역할을 하나의 색으로 풀어서 그 위에서 계산합니다(눌림 상태 층, 비활성 흐림, 유리 틴트). 그라데이션은 그 계산의 입력이 될 수 없습니다.
- **모양, 타이포그래피, 간격, 고도, 모션, 컴포넌트 규칙은 그대로 디자인 시스템의 것입니다.** 같은 브랜드 색을 Material 3로 그리면 큰 곡률과 리플이고, Liquid Glass로 그리면 캡슐과 유리입니다. 이것이 FR-14.1이 지키는 경계이며, 앱 색은 그 경계를 넘지 않습니다. 13.7의 "Host가 보내는 토큰 테이블" 금지는 그대로입니다. 보내는 것은 색 역할의 값 일부이지, 치수나 규칙의 표가 아닙니다.
- **명암별로 따로 줍니다.** 한 색을 라이트와 다크에 같이 쓰면 거의 늘 한쪽에서 틀립니다. 밝은 페이지에 맞춘 진한 주황은 어두운 페이지에서 가라앉습니다.
- **두 명암의 값이 한 번에 갑니다.** `FollowSystem`에서 시스템이 다크로 바뀌면 Renderer가 이미 든 표에서 고릅니다. Host로 묻지 않습니다(14.4의 근거 그대로. 명암 전환이 `SetTheme` 재전송이 되면 안 됩니다).
- `Theme::adaptive`에서는 Renderer가 고른 시스템이 무엇이든 같은 팔레트가 얹힙니다. 브랜드 색은 플랫폼마다 달라지는 것이 아니기 때문입니다.
- **역할로만 덮어씁니다.** 노드 하나의 색을 바꾸는 길은 지금처럼 `Paint`이고, 이것은 앱 전체의 역할을 바꾸는 길입니다. 둘 다 있어야 하고, 둘이 같은 일을 하지 않습니다.

##### 14.10.2 앱이 정하지 않은 역할

- **앱이 정하지 않은 역할은 디자인 시스템의 값입니다.** 역할마다, 명암마다 따로 그렇습니다. 라이트의 `Primary`만 준 앱은 다크의 `Primary`가 디자인 시스템의 것이고, `Background`를 주지 않은 앱의 페이지는 그 시스템의 페이지입니다.
- **잉크 짝을 주지 않은 채움은 Renderer가 잉크를 고릅니다.** `Primary`만 주고 `OnPrimary`를 주지 않으면, 디자인 시스템의 `OnPrimary`가 새 `Primary` 위에서 그 짝에 요구되는 대비(13.1-2: 강조색 3:1, 컨테이너 4.5:1)를 지키면 그것을 쓰고, 지키지 못하면 흰색과 검정 중 대비가 더 높은 쪽을 씁니다. 브랜드 주황 위에 시스템의 흰 글자가 읽히면 흰 글자가 맞고, 노란 브랜드 위에서는 검정이 맞습니다. 앱이 잉크까지 정하면 그 값이 이깁니다.
  - 반대 방향(잉크만 주고 채움은 주지 않음)에는 이 규칙을 적용하지 않습니다. 앱이 잉크만 정했다면 그 잉크가 의도이고, 고칠 대상은 앱의 표입니다.
- **대비는 Rust에서 검사합니다.** `Palette::check(design_system)`이 주어진 디자인 시스템의 표 위에 팔레트를 얹은 결과에서 13.1-2, 13.1-3과 14장의 대비 기준을 어기는 쌍을 돌려줍니다. 앱은 이것을 자기 테스트에서 일곱 시스템 모두에 대해 부릅니다. 디버그 빌드는 시작할 때 어기는 쌍을 한 번 로그로 남깁니다. 실행을 막지는 않습니다. 대비가 조금 모자란 화면이 아무것도 안 뜨는 화면보다 낫고, 판단은 앱의 몫입니다.
- **고대비 모드에서는 앱 색을 쓰지 않습니다.** Windows의 대비 테마나 그에 해당하는 플랫폼 설정이 켜져 있으면 Renderer는 팔레트를 무시하고 디자인 시스템의 고대비 값(없으면 기본 값)으로 그립니다. 사용자가 접근성을 위해 고른 색을 브랜드가 덮어쓰면 안 됩니다(NFR-8).
- **시스템 강조색과의 관계**: 사용자가 OS에서 고른 강조색을 따르는 디자인 시스템(Fluent, Breeze, GNOME 같은)에서 앱이 `Primary`를 정하면 앱의 값이 이깁니다. 정하지 않으면 지금처럼 시스템의 답입니다. 앱이 브랜드 색을 정했다는 것이 "시스템 강조색을 따르지 않겠다"는 말이기 때문입니다.

##### 14.10.3 와이어: 테마 레코드

- **`SetTheme`(명령 태그 9)에 팔레트 참조 하나를 더합니다.** 지금 레코드는 머리 4바이트, u16 넷, 폰트 슬롯 아홉(`TYPE_ROLE_COUNT`, FR-23.2)으로 48바이트입니다. 그 뒤에 `palette: (offset: u32, len: u32)` 8바이트를 붙여 **56바이트**가 됩니다. 팔레트가 없으면 `len = 0`입니다.
- 팔레트 본체는 PR-4의 문자열·블롭 규약대로 같은 arena에 놓이는 고정 길이 항목의 나열입니다. 항목 하나는 8바이트 `(role: u16, scheme: u16, argb: u32)`이고, `scheme`은 `Light=1` 또는 `Dark=2`입니다. `FollowSystem`(3)은 항목에 쓸 수 없습니다. 그것은 고르는 방법이지 명암이 아니기 때문입니다.
- 고정 배열(역할 수 × 2)이 아니라 항목 나열인 이유는 둘입니다. "정하지 않음"을 값 하나(예: 0)로 표시하면 그 값이 색으로 쓰일 수 없게 되는데, 투명 검정도 색이고 앱이 실제로 쓸 수 있습니다. 그리고 `ColorRole`이 늘 때마다(13.1-3이 바로 그런 경우입니다) 레코드 길이가 바뀌지 않습니다.
- 크기: 역할 45개(13.1-3 이후) × 명암 2 = 최대 90항목, 720바이트입니다. 테마가 바뀔 때 한 번이고, 프레임마다 가지 않습니다.
- 모르는 역할 태그, 범위 밖의 `scheme`, 같은 (역할, 명암)의 중복, 8로 나누어지지 않는 `len`은 `ProtocolError`입니다. 프로세스는 죽지 않고, 테마는 잘못된 항목만 빼고 적용됩니다. 테마 하나가 통째로 버려지면 앱이 아무 색도 없는 화면으로 뜨는데, 잘못은 항목 하나에 있습니다.
- 레코드와 항목은 Rust 스키마에 정의하고, 코드젠(FR-7)이 Kotlin 쪽 디코더를 생성합니다. 스키마 해시가 움직이므로 양쪽이 어긋나면 핸드셰이크에서 잡힙니다.
- `Theme`은 지금 `Copy`이고 `const`로 만들 수 있습니다. 팔레트는 `&'static Palette`로 실어 그 성질을 유지합니다. 런타임에 만든 팔레트가 필요하면 `Theme`을 다시 보내는 앱 API(`use_theme`의 설정 경로)가 소유권을 가집니다.

##### 14.10.4 와이어 비용 정리

- `SetTheme` 레코드 48바이트에서 56바이트로. 명령 태그는 그대로 9입니다.
- 팔레트 블롭, 최대 720바이트, 테마가 바뀔 때만.
- `ColorRole` 태그 24-45 추가(13.1-3). 위젯 태그, 속성 태그, 이벤트 태그, 경계 진입점은 늘지 않습니다.

##### 14.10.5 수용 기준

1. `Primary`의 라이트·다크 값을 준 앱의 `Filled` 버튼이 일곱 디자인 시스템 모두에서 그 색으로 채워지고, 버튼의 모양과 눌림 표현은 시스템마다 다릅니다. [**증명됨**: `fr14_10_a_filled_button_takes_the_application_primary_in_every_system`, `fr14_10_the_palette_value_is_what_a_role_resolves_to_in_every_system`]
2. 같은 앱을 `FollowSystem`으로 띄우고 시스템 명암을 바꾸면, Host의 응답이나 `SetTheme` 없이 다크 값으로 바뀝니다. Host로 가는 것은 FR-44의 알림 하나뿐입니다([leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). [**증명됨**: `fr14_10_following_the_system_into_dark_needs_nothing_from_the_host`]
3. 앱이 정하지 않은 역할(예: `Outline`)은 그 디자인 시스템의 값과 같습니다. 라이트 값만 준 역할의 다크 값은 디자인 시스템의 다크 값입니다. [**증명됨**: `fr14_10_a_role_left_unsaid_is_the_systems_in_each_scheme`, `fr14_10_a_role_left_unsaid_is_the_systems_own`]
4. `Primary`만 주고 `OnPrimary`를 주지 않은 경우, Renderer가 고른 잉크가 3:1 이상입니다. 밝은 노랑과 진한 남색 두 경우에서 서로 다른 잉크(검정과 흰색)가 나옵니다. [**증명됨**: `fr14_10_an_ink_left_unsaid_is_chosen_to_read_on_the_new_fill`(Rust와 렌더러, 노랑과 남색)]
5. `Palette::check`가 대비를 어기는 쌍을 돌려주고, 어기지 않는 팔레트에는 빈 목록을 돌려줍니다. [**증명됨**: `fr14_10_the_check_reports_what_does_not_read_and_nothing_else`]
6. 고대비 모드가 켜진 Windows에서 팔레트를 준 앱이 팔레트 없이 띄운 앱과 같은 색으로 그려집니다. 수동 확인입니다. [**손 확인 대기**: darkpyonix#141(Windows VM). 고대비에서 팔레트를 비켜 두는 논리는 `fr14_10_high_contrast_sets_the_palette_aside`]
7. 56바이트 `SetTheme`과 팔레트 블롭이 PR-4 프로토콜 벡터에 들어가 양쪽에서 같은 바이트로 왕복합니다. 팔레트가 없는 테마는 `len = 0`입니다. [**증명됨**: `fr14_10_set_theme_is_56_bytes_and_carries_the_palette_behind_it`, `fr14_10_the_vector_palette_round_trips`, `fr14_10_the_theme_in_the_vector_carries_its_palette`]
8. 모르는 역할 태그, `scheme = 3`, 중복 항목이 각각 `ProtocolError`가 되고, 나머지 항목은 적용되며, 프로세스가 죽지 않습니다. [**증명됨**: `fr14_10_a_bad_entry_is_reported_and_the_rest_still_apply`, `fr14_10_a_bad_palette_entry_is_reported_and_the_rest_apply`(모르는 역할, `scheme = 3`, 중복)]

코드 색 역할에 대한 기준(일곱 시스템의 대비, 리터럴 없는 강조, 시스템마다 다른 키워드 색, 스키마 회귀)은 13.1-3에 있습니다.

##### 14.10.6 열린 질문

- **팔레트를 디자인 시스템별로 줄 것인가.** 이 항목은 `adaptive`에서 한 팔레트가 어느 시스템에나 얹히게 했습니다. 브랜드가 "macOS에서는 유리 위에서 더 밝은 주황"처럼 시스템별 값을 원하면 `(design_system, role, scheme)` 항목이 필요합니다. 지금은 넣지 않았고, 요청한 앱의 브랜드 지침이 그것을 요구하는지 확인이 필요합니다.
- **씨앗 색에서 팔레트 만들기.** Material 3는 색 하나에서 배색 전체를 만드는 알고리즘(dynamic color)이 있습니다. 다른 여섯 시스템에는 없으므로 이 항목은 값을 직접 주게 했습니다. Material 3 전용 편의 함수(`Palette::from_seed`)를 Host 쪽에 둘지는 정하지 않았습니다.

#### 14.11 디자인 시스템 라이브러리의 두 층 (`Agreed`, 진행 중, 이슈 #39)

> **현황(2026-10-04).** 디자인 시스템 소스는 포크(`compose-multiplatform-core-extended`의 `extended/design-systems/`)로 옮겨졌습니다(PR #86). 1층 라이브러리 일곱 개와 2층 `org.thisisthepy.compose.adaptive`로 나누는 일, 그리고 남은 좌표 이동은 두 포크의 `chore/thisisthepy-coordinates` 브랜치에 있고 병합되지 않았습니다. compose-rust 쪽은 초안 PR #109입니다(#39).

INTENT D19의 2026-10-03 결정입니다. 디자인 시스템은 `compose-multiplatform-core-extended`에서 Compose 라이브러리로 나가고, 두 층으로 나뉩니다.

> "컴포넌트 라이브러리로 하되" (2026-10-03)

> "2층으로 가고, 개들은 adaptive 디자인 시스템 패키지 명을 쓰면 될거같네." (2026-10-03)

##### 14.11.1 1층: 디자인 시스템마다 하나의 컴포넌트 라이브러리

- 패키지는 `org.thisisthepy.compose.material3`, `org.thisisthepy.compose.cupertino`, `org.thisisthepy.compose.fluent`, `org.thisisthepy.compose.gnome`, `org.thisisthepy.compose.breeze`, `org.thisisthepy.compose.deepin`, `org.thisisthepy.compose.liquidglass` 일곱 개입니다.
- **일곱 개 모두 material3의 모양을 가집니다.** `XxxTheme` 컴포저블(`CupertinoTheme`, `FluentTheme`, ...), `ColorScheme`, `Typography`, `Shapes`, 그리고 컴포넌트입니다. 공개 API의 이름, 매개변수, 기본값을 두는 방식은 `androidx.compose.material3`를 본뜹니다. 그 시스템에 대응물이 없는 material3 컴포넌트는 만들지 않아도 되지만, 있는 것은 material3와 같은 이름과 같은 모양의 시그니처를 씁니다.
- **`org.thisisthepy.compose.material3`는 `androidx.compose.material3` 위의 어댑터입니다.** 컴포넌트를 다시 그리지 않고 위임합니다. 어댑터가 하는 일은 공통 계약(14.11.3)의 역할과 토큰을 material3의 `ColorScheme`, `Typography`, `Shapes`로 옮기는 것입니다.
- 1층 라이브러리는 서로에게도, 2층에도 의존하지 않습니다. 의존하는 것은 공통 계약(14.11.3)과 Compose뿐입니다.

##### 14.11.2 2층: `org.thisisthepy.compose.adaptive`

- 디자인 시스템에 매이지 않는 중립 컴포넌트(`Button`, `TextField`, `DatePicker`, ...)를 둡니다. 각 컴포넌트는 **현재 테마의 1층 구현에 위임합니다.** 스스로 그리지 않습니다.
- 진입점은 `MaterialTheme`의 관례를 따릅니다.

```kotlin
@Composable
fun AdaptiveTheme(
    designSystem: DesignSystem = DesignSystem.platformDefault(),
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
)
```

- `designSystem`의 기본값은 실행 중인 플랫폼의 디자인 시스템입니다. 어느 플랫폼이 어느 시스템인지는 14.3의 adaptive 기본값과 같은 대응입니다.
- **compose-rust의 렌더러는 기본으로 이 층을 씁니다.** 14.3의 `Theme::adaptive`는 `AdaptiveTheme`의 기본값으로, `Theme::unified(ds)`는 `designSystem = ds`로 내려갑니다. 렌더러가 1층을 직접 부르는 길을 따로 두지 않습니다.
- 2층은 1층 일곱 개 전부와 공통 계약에 의존합니다.

##### 14.11.3 공통 계약: `org.thisisthepy.compose.designsystem`

- 역할 enum(`ColorRole`, `TypeRole`, `ShapeRole`, `SpaceRole`과 컴포넌트 변형), `DesignSystem` 인터페이스, 토큰을 둡니다. 두 층이 모두 이것에 의존합니다.
- **adaptive에 합치지 않습니다.** adaptive는 1층 전부에 의존하고 1층은 adaptive에 의존하면 안 됩니다. 계약이 adaptive 안에 있으면 1층이 계약을 쓰려고 adaptive에 의존하게 되어 순환이 생깁니다. 별도 모듈로 두면 의존은 `designsystem ← 1층 ← adaptive` 한 방향입니다.

##### 14.11.4 이름이 비슷한 다른 것

JetBrains의 `androidx.compose.material3.adaptive`는 적응형 레이아웃(창 크기 클래스) 라이브러리이며 `org.thisisthepy.compose.adaptive`와 무관합니다. 네임스페이스가 달라 부딪히지 않습니다.

##### 14.11.5 수용 기준

1. **"adaptive 컴포넌트 × 일곱 디자인 시스템" 표에 빈 칸이 하나라도 있으면 실패하는 테스트가 있습니다.** adaptive의 모든 컴포넌트가 일곱 시스템 각각에서 1층 구현으로 해석되어야 합니다. 1층에 대응물이 없는 칸도 비워 두지 않고, 그 시스템의 컴포넌트로 채웁니다.
2. **"material3 컴포넌트 목록 × 각 1층 라이브러리" 표를 진행 척도로 기록합니다.** 이 표는 통과와 실패를 가르지 않습니다. 1층 라이브러리 각각이 material3의 모양을 얼마나 덮었는지를 보여 주는 숫자이고, 바뀔 때마다 갱신합니다.
3. 1층 일곱 모듈 어디에도 `org.thisisthepy.compose.adaptive`에 대한 의존이 없고, 1층 모듈 사이의 의존도 없습니다. 빌드 설정을 읽는 검사로 확인합니다.
4. `AdaptiveTheme`을 인자 없이 부르면 실행 중인 플랫폼의 디자인 시스템이 선택되고, `darkTheme`의 기본값은 시스템의 명암을 따릅니다.
5. `org.thisisthepy.compose.material3`의 컴포넌트가 `androidx.compose.material3`의 같은 컴포넌트로 그려집니다(어댑터이며 다시 그린 것이 아님).
6. compose-rust 렌더러가 `Theme::adaptive`와 `Theme::unified`를 2층의 `AdaptiveTheme`으로 내립니다.

##### 14.11.6 플랫폼에 대응물이 없는 컴포넌트

> 소유자 결정(2026-10-03, 질문에 대한 답 "둘 다"): 1층은 대응물이 없어도 그 시스템의 스타일로 만들되 비표준으로 표시하고, 2층은 그 플랫폼이 실제로 쓰는 대체 방식으로 그립니다.

- **1층.** 플랫폼에 대응물이 없는 material3 컴포넌트도 그 디자인 시스템의 스타일로 만들어 둡니다(예: Cupertino 스타일 FAB, GNOME 스타일 Time Picker). 이런 컴포넌트는 KDoc에 "비표준"이라고 적고, 필요한 곳에는 opt-in 어노테이션(`@NonNativeComponent`)을 붙입니다. 대응표의 그 칸에는 대응물이 없다는 근거가 되는 플랫폼 가이드 링크를 함께 적습니다.
- **2층(adaptive).** 기본값은 그 플랫폼이 쓰는 대체 방식으로 그리는 것입니다. 예를 들어 Cupertino에서 FAB는 내비게이션 바 오른쪽의 + 버튼으로 그립니다. 어떤 컴포넌트가 어떤 대체 방식으로 가는지를 대응표에 적습니다.
- **대응표 테스트.** 1층 표는 모든 칸이 채워져야 하고, 비표준 표시가 붙은 칸을 따로 셉니다. 2층 표는 칸마다 플랫폼 대체 방식이 지정되어 있어야 하며, 지정되지 않은 칸이 있으면 실패합니다.
- **비표준 목록.** 시스템마다 다른 후보는 FAB, Navigation Rail, Snackbar, Chip, Time Picker, Tooltip(iOS), Carousel입니다. 각 칸은 그 시스템의 공식 가이드(Apple Human Interface Guidelines, Fluent 2, GNOME HIG, KDE HIG, Deepin 디자인 문서)의 링크로 확인한 뒤 확정합니다.

**1.0.0의 범위**: 1번 표의 행은 compose-rust가 먼저 쓰는 컴포넌트(FR-15의 위젯 어휘)입니다. 그 행들이 일곱 칸 모두 채워진 것이 1.0.0이고, material3 목록의 나머지(2번 표)는 그 뒤에 채웁니다.

### FR-15 위젯 어휘 (`Agreed`)

M0의 위젯 9개는 데모를 굴리는 데 필요했던 만큼이지 설계된 범위가 아니었습니다. 1.0의 목표 어휘를 여기에 고정합니다.

#### 15.1 기준: 세 시스템 공통 축

위젯은 **Material 3, Cupertino, Fluent 2 모두에 대응물이 있는 것만** 코어 스키마에 넣습니다. 세 곳에 다 있어야 FR-14의 역할 기반 설계가 성립합니다. 위젯이 역할만 내보내고 그리는 방법은 디자인 시스템이 정하려면, 애초에 세 시스템이 그 개념을 공유해야 합니다.

`androidx.compose.material3`를 1:1로 미러링하지 않는 이유가 이것입니다. `AssistChip`, `NavigationRail`, `ExtendedFloatingActionButton`은 Material 고유 어휘이고 Cupertino에 대응물이 없습니다. 코어에 넣으면 Cupertino와 Fluent는 Material을 흉내 내는 스킨이 되고, FR-14.2의 "네 번째 디자인 시스템을 추가할 때 위젯 코드를 건드리지 않는다"가 무너집니다. 그런 위젯은 FR-11 확장 패키지가 맡습니다.

#### 15.2 코어 어휘

기존(태그 1-9): `Column=1, Row=2, Box=3, Text=4, TextField=5, Button=6, Spacer=7, LazyColumn=8, ScrollColumn=9`

추가(태그 10-25):

| 태그 | 위젯 | 세 시스템 대응 |
|---|---|---|
| 10 | `Image` | 공통. FR-16 에셋 핸들을 받습니다 |
| 11 | `Icon` | 공통. FR-16 에셋 핸들과 `ColorRole` 틴트 |
| 12 | `Checkbox` | Material Checkbox / UIKit 체크 / Fluent CheckBox |
| 13 | `RadioButton` | 공통 |
| 14 | `Switch` | Material Switch / UISwitch / Fluent Toggle |
| 15 | `Slider` | 공통 |
| 16 | `ProgressIndicator` | 공통. `determinate: bool`, `circular: bool`, `color: Paint`, `track_color: Paint` |
| 17 | `Divider` | 공통. `vertical: bool` |
| 18 | `Card` | Material Card / 그룹 박스 / Fluent Card |
| 19 | `Surface` | 배경과 고도를 갖는 컨테이너. FR-13.5 Elevation을 씁니다 |
| 20 | `Dialog` | 공통. 모달. 위치와 애니메이션은 디자인 시스템 규칙 |
| 21 | `Menu` | 공통. 앵커 노드에 붙는 팝업 |
| 22 | `Tabs` | Material TabRow / UISegmentedControl / Fluent Pivot |
| 23 | `TopAppBar` | Material TopAppBar / UINavigationBar / Fluent CommandBar |
| 24 | `LazyRow` | FR-8 윈도잉의 가로 축 |
| 25 | `Tooltip` | 공통. 데스크톱 전용 동작이 아니라 접근성 설명으로도 쓰입니다 |
| 26 | `Canvas` | FR-17의 커스텀 드로잉 |
| 27 | `DatePicker` | Material DatePicker / `UIDatePicker` / Fluent CalendarDatePicker |
| 28 | `TimePicker` | Material TimePicker / `UIDatePicker`(시간 모드) / Fluent TimePicker |
| 29 | `Dropdown` | 목록에서 하나 고르기. Material ExposedDropdownMenu / Cupertino Picker / Fluent ComboBox |

#### 15.2.1 선택기(picker)에 대한 주의

날짜와 시간 선택기는 세 시스템에서 **겉모습만 다른 것이 아니라 상호작용 자체가 다릅니다.** Material은 달력 격자와 다이얼, Cupertino는 휠, Fluent는 달력 플라이아웃입니다. FR-14의 역할 기반 설계가 특히 중요한 자리입니다. 위젯은 **값과 범위와 변경 이벤트만** 내보내고, 어떤 방식으로 고르게 할지는 전적으로 디자인 시스템이 정합니다. Host가 "휠로 고르게 하라"고 지시할 수 있는 속성을 두면 안 됩니다.

- 값은 에폭 기준 정수로 주고받습니다. 날짜는 `days: i64`(1970-01-01 기준), 시간은 `minutes: u32`(자정 기준). 고정 레이아웃을 유지하고 타임존 해석이 경계를 넘지 않습니다.
- **타임존과 로케일은 Renderer가 소유합니다(D5).** 표시 형식, 주 시작 요일, 12/24시간제는 플랫폼 설정을 따릅니다. Host가 형식 문자열을 보내는 경로는 두지 않습니다. 보내면 플랫폼을 따라간다는 말이 거짓이 됩니다.
- 범위 제한은 `min`과 `max`로 같은 단위로 보냅니다.

#### 15.2.10 칩, 떠 있는 동작 버튼, 가로 스크롤

15.3이 앞의 둘을 "Material 고유 어휘"라며 뺐습니다. 21.1이 `NavigationBar`와 `BottomSheet`에 대해 같은 실수를 한 번 바로잡았고, 이 둘도 같습니다. 기준은 이름이 아니라 개념입니다.

- **`Chip`**: 고르거나 거르는 작은 토큰입니다. Material은 칩, Cupertino는 둥근 필터 알약, Fluent는 태그 버튼, GNOME은 pill 버튼입니다. 여섯 시스템 모두에 있습니다. 선택 상태(`selected`)와 클릭만 내보내고, 모양은 디자인 시스템이 정합니다.
- **`FloatingAction`**: 화면의 기본 동작 하나를 눈에 띄게 두는 것입니다. Material은 떠 있는 원형 버튼, Cupertino는 바 위의 큰 동작 버튼이나 오른쪽 위의 더하기, Fluent는 강조 버튼입니다. **떠 있는 것은 Material의 답이지 개념이 아닙니다.** 어디에 어떻게 놓을지는 디자인 시스템이 정하고, Host는 아이콘과 라벨과 클릭만 줍니다.
- **`ScrollRow`**: 13.6이 미뤄 둔 것입니다. `ScrollColumn`의 축만 바꾼 것이고 새 프로토콜이 없습니다.

수용 기준: 셋 각각이 여섯 디자인 시스템에서 렌더링되고 `DesignShowcase`에 나타나며, `FloatingAction`이 최소 두 시스템에서 **서로 다른 자리에** 놓입니다. 같은 자리에 같은 모양으로 여섯 번 그려지면 실패입니다.

여기까지가 15.2의 어휘 32개이고, FR-21이 탐색과 시트로 35개까지 넓힙니다.

#### 15.2.11 배지 (`Draft`)

다른 것에 붙어서 그것의 상태를 짧게 알리는 작은 표시입니다. 개수(읽지 않은 3개), 점(새것이 있음), 짧은 글자(새로움) 셋 중 하나를 싣습니다. Material은 `Badge`/`BadgedBox`, iOS와 macOS는 탭 바와 독 아이콘의 빨간 개수 표시, Fluent는 `CounterBadge`와 `PresenceBadge`, GNOME은 사이드바 행의 개수 알약입니다. 일곱 시스템 모두에 대응물이 있습니다.

- **`Badge` 위젯 하나, 쓰임 둘.** 자식이 하나 있으면 그 자식에 붙습니다(아이콘, 아바타, 탐색 항목). 자식이 없으면 혼자 서는 표시가 됩니다(목록 행 끝의 개수). 이름은 Compose의 `Badge`이고, 자식에 붙는 경우는 `BadgedBox`에 해당합니다.
- 속성: `value`(개수, 선택), `text`(짧은 글자, 선택), 둘 다 없으면 점입니다. 색은 `ColorRole`로 줍니다(기본은 `Error`). 리터럴 색을 받는 경로는 두지 않습니다.
- **붙는 자리와 모양, 큰 수의 표기는 디자인 시스템이 정합니다.** 오른쪽 위에 겹칠지, 행 끝에 둘지, 99를 넘으면 `99+`로 줄일지는 시스템의 규칙입니다. Host가 위치나 상한을 지정하는 속성을 두지 않습니다.
- 상태 표시(실행 중 스피너, 승인 대기 경고 아이콘)는 배지가 아닙니다. 그것은 `ProgressIndicator`와 `Icon`이고, 배지는 그 옆에 개수나 점을 붙일 때 씁니다.
- 접근성: 배지의 내용은 붙은 자식의 접근성 설명에 덧붙습니다("받은 편지함, 읽지 않음 3개"). 배지만 따로 읽히지 않습니다.
- 위젯 태그 40. 속성 태그는 15.2.2의 블록 규칙에 따라 새 블록을 엽니다. 위젯과 속성은 Rust 스키마(`schema.rs`)에 정의하고 Kotlin 쪽은 codegen이 생성합니다(FR-7).

수용 기준:
1. 배지가 일곱 디자인 시스템에서 그려지고 `DesignShowcase`에 나옵니다. 자식에 붙은 것과 혼자 선 것, 개수, 점, 짧은 글자를 모두 보여 줍니다.
2. 같은 개수(예: 120)가 최소 두 시스템에서 서로 다르게 표기되거나 서로 다른 자리에 붙습니다. 일곱 번 같은 모양이면 실패입니다.
3. 자식에 붙은 배지의 내용이 그 자식의 접근성 설명에 들어갑니다.
4. 값만 바뀌면 그 노드의 속성 하나만 바뀌고 자식은 다시 그려지지 않습니다.

#### 15.2.12 분할 창 (`Draft`)

> **현황(2026-10-25).** develop에 있고 Kotlin 테스트 `fr15_2_12_*`가 19개 있습니다. 상태는 `Draft`로 남습니다. 기준 9의 화면 낭독기 수동 확인이 남았기 때문입니다.

옆 칸과 본문 둘을 나란히 놓고, 그 사이의 경계선을 사용자가 끌어 옆 칸의 폭을 바꾸는 것입니다. 요청한 앱(Ember, AI IDE 클라이언트)은 데스크톱에서 세션 목록과 대화를 두 열로 놓고, 폰에서는 목록을 먼저 보이고 하나를 고르면 대화로 넘어가는 한 열 쌓기로 씁니다.

일곱 시스템 모두에 대응물이 있습니다. Apple은 `NSSplitView`/`NSSplitViewController`(사이드바는 끌어서 폭을 바꾸고 끝까지 밀면 접힙니다)와 iPad의 `UISplitViewController`, Fluent는 `SplitView`와 `TwoPaneView`, GNOME은 `AdwNavigationSplitView`와 `AdwOverlaySplitView`(좁아지면 쌓기나 덮기로 바뀝니다), KDE는 Kirigami의 열 보기와 `QSplitter`, Material 3는 adaptive의 list-detail 창 배치(`ListDetailPaneScaffold`)와 그 끌기 손잡이(`PaneExpansionDragHandle`)입니다. 이름은 Compose에 안정 API로 같은 이름이 없으므로 개념 이름 `SplitPane`을 씁니다.

**`Navigation`(FR-21)과는 다른 것입니다.** `Navigation`은 목적지 집합 중 하나를 고르는 개념이고 서랍의 폭은 디자인 시스템이 정합니다. 분할 창은 내용 두 덩어리를 나란히 놓는 배치이고, 옆 칸에 무엇이 들어가는지(세션 목록, 파일 트리)는 Host가 정합니다. 둘은 겹쳐 쓸 수 있습니다. `Navigation`의 본문 안에 분할 창이 들어가는 것이 정상적인 모양입니다.

##### 15.2.12.1 모양

- **자식은 정확히 둘입니다.** 첫째가 옆 칸, 둘째가 본문입니다. 옆 칸은 읽는 방향의 시작 쪽에 놓이고, 오른쪽에서 왼쪽으로 읽는 로케일에서는 거울처럼 뒤집힙니다. 자식 수가 둘이 아니면 `ProtocolError`이고 프로세스는 죽지 않으며, 그 노드는 자식들을 세로로 쌓아 그립니다. `Navigation`이 자식을 인덱스로 나누지 않은 이유(목적지 수가 조건에 따라 달라진다)가 여기에는 없습니다. 칸은 늘 둘이고, 옆 칸을 감추는 것은 자식을 빼는 것이 아니라 접는 것입니다(15.2.12.3).
- **경계선의 생김새와 잡히는 폭은 디자인 시스템이 정합니다.** 머리카락 선인지, 손잡이가 있는지, 보이는 선보다 잡히는 띠가 얼마나 넓은지, 마우스를 올렸을 때 커서가 무엇으로 바뀌는지는 `ComponentRules`의 답입니다(FR-14.1). Host가 두께나 색을 정하는 속성을 두지 않습니다. 13.9의 구분선과 같은 이유입니다.
- 옆 칸의 기본 폭도 디자인 시스템이 정합니다. Host가 `Value`를 보내지 않으면 그 시스템의 사이드바 폭으로 엽니다.

##### 15.2.12.2 끄는 동안의 폭은 Renderer의 상태이고, 끝난 폭은 Host가 압니다

- **끄는 동안 경계를 넘는 것은 없습니다(D5).** 포인터를 따라가는 경계선 위치는 스크롤 위치, 슬라이더 엄지(15.2.4)와 같은 부류입니다. 끄는 매 프레임 Rust를 왕복하면 그만큼 VirtualDom을 돌고, 그것은 NFR-9 위반입니다.
- **끌기가 끝나면 Host가 최종 폭을 한 번 받습니다.** 기존 `OnValueChange`(속성 6) 핸들러로 기존 `ValueChanged`(이벤트 16)를 보내고, 값은 옆 칸의 폭(dp)입니다. 새 이벤트 태그는 없습니다.
  - Host가 알아야 하는 이유는 **다음 실행에서 같은 폭으로 여는 것**입니다. macOS의 사이드바는 폭을 기억하고(`NSSplitView`의 autosave), 기억하지 않는 사이드바는 매번 다시 끌어야 하는 사이드바입니다. 그런데 기억하려면 저장소가 필요하고, 저장소(설정 파일, 그 입출력)는 도메인 상태이며 Host 워커의 일입니다(PR-3). Renderer에는 앱 단위 저장 경로가 없고, 이 기능을 위해 만들 이유도 없습니다.
  - 끝에 한 번이므로 비용은 끌기 한 번에 이벤트 한 건입니다. 슬라이더가 이미 같은 규약입니다.
- **`Value`(속성 51)가 옆 칸 폭의 시작값이고, 바깥에서 들어온 변경을 전달하는 통로입니다.** 15.2.4의 `Checked`/`Value`와 같은 규약입니다. 앱은 받은 폭을 자기 신호에 다시 써 두어야 하고, 그렇게 하지 않으면 Host가 같은 값을 다시 보낼 때 diff가 아무것도 보내지 않습니다. 이것은 슬라이더와 토글에 이미 있는 규칙이며, 새 규칙이 아닙니다.
- 창 크기가 바뀌어 옆 칸이 줄어드는 것(15.2.12.3)은 사용자가 끈 것이 아니므로 보고하지 않습니다. 창이 다시 넓어지면 사용자가 마지막으로 정한 폭으로 돌아갑니다. 창을 잠깐 좁혔다고 저장된 폭이 줄어들면 안 되기 때문입니다.

##### 15.2.12.3 최소, 최대, 접힘

- **`Min`(52)과 `Max`(53)가 옆 칸 폭의 범위(dp)입니다.** 보내지 않으면 디자인 시스템의 값을 씁니다. 경계선은 이 범위 밖으로 끌리지 않습니다.
- **본문에도 최소 폭이 있고, 그것은 디자인 시스템이 정합니다.** 창이 좁아지면 먼저 옆 칸이 `Min`까지 줄고, 그래도 본문이 자기 최소보다 좁아지면 표현이 바뀝니다(15.2.12.4). 본문이 읽을 수 없을 만큼 좁아진 두 열은 어느 시스템에서도 정답이 아닙니다.
- **접을 수 있는지는 앱이 정합니다.** 새 속성 `Collapsible`(bool, 기본 거짓)입니다. 참이면 `Min`보다 디자인 시스템이 정한 거리 이상 더 끌었을 때 옆 칸이 접힙니다. `NSSplitView`의 `canCollapseSubview`와 같은 동작입니다. 어떤 옆 칸은 감출 수 있고(세션 목록) 어떤 것은 감추면 화면이 성립하지 않으므로(설정 화면의 항목 목록), 이것은 디자인 시스템이 아니라 앱의 의미입니다.
- **접힘도 같은 이벤트입니다.** 접히면 `ValueChanged`가 `0.0`으로 한 번 갑니다. Host가 `Value = 0`을 보내면 접힌 채로 엽니다. 펼치면(경계선을 다시 끌어내거나, 키보드로, 또는 Host가 0이 아닌 `Value`를 보내서) 펼친 폭이 다시 한 번 갑니다. 접힘을 따로 나르는 속성과 이벤트를 두면 "폭이 몇인가"와 "보이는가"라는, 한 숫자로 말할 수 있는 것에 이름이 둘 생깁니다. 접기 전 폭은 Renderer가 기억해 두었다가 펼칠 때 씁니다.
- 앱이 "사이드바 토글" 버튼을 두려면 `Value`를 0과 마지막 폭 사이에서 바꿔 보내면 됩니다. 아이콘은 기존 `IconRole::Sidebar`(19)입니다.

##### 15.2.12.4 좁은 자리에서는 쌓습니다

- **표현은 Renderer가 고릅니다.** 21.2가 탐색에 대해 Host 분기를 거부한 세 이유가 그대로 적용됩니다. Renderer가 이미 폭을 알고, 분기하면 칸의 노드가 지워졌다 다시 만들어지며, 선언 하나가 폰과 데스크톱에서 그 플랫폼답게 나오는 것이 이 프로젝트의 주장입니다.
- 표현은 셋입니다. `SideBySide`(두 열), `Overlay`(본문이 자리를 다 쓰고 옆 칸은 그 위로 덮여 나옴), `Stacked`(한 번에 한 칸). `ComponentRules`의 `splitPane(WindowSizeClass)`가 답하고, 기본 대응은 `Compact→Stacked`, `Medium→SideBySide`(옆 칸 `Min`과 본문 최소의 합이 들어가지 않으면 `Overlay`), `Expanded→SideBySide`입니다. GNOME이 `Medium`에서 `Overlay`로 답하는 것처럼 시스템이 달리 답해도 위젯 코드는 바뀌지 않습니다.
- **크기 클래스는 창이 아니라 분할 창 자신의 폭으로 셉니다.** 경계는 FR-20의 600dp/840dp 그대로입니다. `CollapseBelow`를 준 분할 창은 15.2.12.9를 따릅니다. 분할 창은 `Navigation`의 본문처럼 창보다 좁은 자리에 놓일 수 있고, 그때 창의 클래스로 고르면 넓은 창 안의 좁은 칸에 두 열을 억지로 넣게 됩니다. 이 측정은 Renderer 안에서 끝나며 이벤트를 보내지 않습니다. `LazyGrid`의 `min_column_width`(FR-25)와 같은 종류의 판단입니다.
- **쌓였을 때 어느 칸이 보이는지는 `SelectedIndex`(42)입니다.** 0이 옆 칸, 1이 본문입니다. 폰에서 세션을 고르는 것은 도메인 사건이므로(어느 세션을 열지 Host가 압니다) Host가 1을 보냅니다. Renderer는 칸 전환 애니메이션을 스스로 돌립니다(D5). 두 열이나 덮기 표현에서 이 속성은 읽지 않습니다.
- **본문에서 돌아오는 것은 Renderer가 받습니다.** 시스템 뒤로 가기(Android의 뒤로, iOS의 가장자리 쓸기)와 디자인 시스템이 그리는 뒤로 버튼입니다. 돌아오면 Renderer가 곧바로 옆 칸을 보이고, `OnDismiss`(41) 핸들러로 `Clicked`를 한 번 보냅니다. Host는 그것을 받아 선택을 비우고 `SelectedIndex`를 0으로 맞춥니다. `Sheet`(21.3)와 같은 규약이고 새 이벤트 태그가 없습니다.
- 표현이 바뀌는 동안 두 칸의 노드는 새로 만들어지지 않습니다. 21.7의 2번과 같은 성질입니다.
- 창을 좁혔다가 다시 넓히면 옆 칸은 사용자가 정한 폭으로 돌아옵니다.

##### 15.2.12.5 키보드와 접근성

- **경계선은 포커스를 받습니다.** 탭 순서는 옆 칸의 내용, 경계선, 본문의 내용 순입니다. 마우스가 없는 사용자에게 끌 수 없는 경계선은 고정된 경계선이고, 그러면 폭을 바꾼다는 기능이 그 사용자에게는 없습니다.
- 포커스를 받은 경계선에서 왼쪽·오른쪽 화살표는 디자인 시스템이 정한 한 걸음만큼 폭을 바꾸고(읽는 방향을 따라 뒤집힙니다), Home과 End는 `Min`과 `Max`로 보냅니다. `Collapsible`이면 Enter가 접고 펼칩니다. 이 키들은 Renderer가 소비하고 Host의 `OnKeyDown`으로 가지 않습니다(FR-12). 경계선에 포커스가 있을 때의 화살표는 경계선의 것이기 때문입니다.
- **키보드로 바꾼 폭도 끝난 뒤에 한 번만 보고합니다.** 키를 누르고 있어 반복되는 동안에는 보내지 않고, 키를 뗄 때 한 번 보냅니다. 끄는 것과 같은 규칙입니다.
- 플랫폼에 사이드바를 여닫는 표준 단축키가 있으면 Renderer가 그것을 받습니다(macOS는 Control Command S, 메뉴 항목 "사이드바 보기/가리기"). `Collapsible`일 때만입니다.
- 접근성 의미: 경계선은 분할자(splitter) 역할과 현재 값, 범위를 가진 조절 가능한 요소로 드러납니다. 화면 낭독기가 "사이드바, 280"처럼 읽고, 늘리기·줄이기 동작으로 바꿀 수 있습니다. 이름은 `Text`(속성 1)로 줄 수 있고, 주지 않으면 Renderer가 플랫폼 로케일의 "사이드바"를 씁니다.

##### 15.2.12.6 와이어 비용

- 위젯 태그 42 `SplitPane`.
- 새 속성은 하나입니다. `Collapsible`(bool), 속성 태그 90. 15.2.2의 규칙대로 `SplitPane`의 블록 90-99를 엽니다.
- 15.2.12.9가 `CollapseBelow`(f32, dp), 속성 태그 91을 더합니다.
- 나머지는 기존 태그를 씁니다. `Value`(51), `Min`(52), `Max`(53), `OnValueChange`(6), `SelectedIndex`(42), `OnDismiss`(41), `Text`(1).
- 새 이벤트 태그, 새 명령 태그, 새 경계 진입점이 없습니다.
- 위젯과 속성은 Rust 스키마(`schema.rs`)에 정의하고 Kotlin 쪽은 codegen이 생성합니다(FR-7). 스키마 해시가 움직입니다.
- Renderer 쪽은 `ComponentRules`에 `splitPane(WindowSizeClass)` 하나를 더하고, 21.6처럼 기본 구현을 둡니다. 일곱 시스템 모두 재정의하지 않아도 컴파일되고 자기 색으로 그려집니다.

##### 15.2.12.7 수용 기준

1. 1100dp 창에서 분할 창이 두 열로 그려지고, 경계선을 끄는 동안 Host로 가는 이벤트가 없으며, 놓으면 `ValueChanged`가 **정확히 한 번** 옆 칸 폭(dp)을 싣고 갑니다.
2. `Value = 320`으로 연 분할 창의 옆 칸이 320dp입니다. `Min = 200`, `Max = 400`이면 경계선이 그 범위 밖으로 끌리지 않습니다.
3. `Collapsible`인 분할 창에서 `Min`보다 더 끌면 옆 칸이 접히고 `ValueChanged`가 `0.0`으로 한 번 갑니다. `Value = 0`으로 열면 접힌 채로 열립니다. 펼치면 접기 전 폭으로 돌아오고 그 폭이 한 번 보고됩니다. `Collapsible`이 거짓이면 접히지 않습니다.
4. 같은 선언이 폭 500dp에서 한 칸씩 쌓이고(`Stacked`), 1100dp에서 두 열로 그려집니다. 넓혔다 좁히는 동안 두 칸의 `Create` 레코드가 나오지 않습니다.
5. 넓은 창 안의 500dp 자리에 놓인 분할 창이 쌓기로 그려집니다. 크기 클래스를 창이 아니라 자기 폭으로 세는 것을 확인합니다.
6. 쌓기에서 `SelectedIndex = 1`이면 본문이 보이고, 시스템 뒤로 가기나 뒤로 버튼으로 돌아오면 옆 칸이 보이며 `OnDismiss`로 `Clicked`가 정확히 한 번 갑니다.
7. 창을 좁혀 옆 칸이 줄어드는 동안 이벤트가 가지 않고, 다시 넓히면 사용자가 정한 폭으로 돌아옵니다.
8. 키보드만으로 경계선에 포커스를 옮기고 화살표로 폭을 바꿀 수 있으며, 키를 뗄 때 `ValueChanged`가 한 번 갑니다. Home과 End가 `Min`과 `Max`로 보냅니다.
9. 화면 낭독기가 경계선을 이름과 현재 폭을 가진 조절 요소로 읽습니다(VoiceOver, 내레이터, Orca). 이 항목은 수동 확인이며 §7과 같은 방식으로 native-image 빌드에서 기록합니다.
10. 일곱 디자인 시스템에서 렌더링되고 `DesignShowcase`에 나옵니다. 경계선의 생김새가 최소 두 시스템에서 다르고(머리카락 선과 손잡이), 최소 한 시스템이 `Medium`에서 다른 표현을 답합니다.
11. 자식이 둘이 아닌 분할 창은 `ProtocolError`를 보내고 프로세스가 죽지 않습니다.
12. `Collapsible`이 PR-4 프로토콜 벡터에 들어가 Rust와 Kotlin 양쪽에서 같은 바이트로 왕복합니다.
13. `collapse_below(720.0)`인 분할 창이 700dp 자리에서 `SelectedIndex`의 칸 하나만 그리고, 740dp 자리에서 두 열로 그립니다(`fr15_2_12_collapse_below_stacks_under_its_own_threshold`).
14. `collapse_below(480.0)`인 분할 창이 520dp 자리(크기 클래스 `Compact`)에서 쌓이지 않습니다. 옆 칸 `Min`과 본문 최소가 들어가지 않으면 `Overlay`입니다(`fr15_2_12_collapse_below_lowers_the_stacking_line_below_compact`).
15. 넓은 창 안의 700dp 자리에 놓인 `collapse_below(720.0)` 분할 창이 쌓입니다. 창이 아니라 자기 폭으로 잰다는 것을 확인합니다(`fr15_2_12_collapse_below_measures_its_own_width`).
16. 경계를 여러 번 넘나드는 동안 두 칸의 `Create` 레코드가 나오지 않고, Host로 가는 이벤트가 없으며, 돌아오면 옆 칸이 사용자가 정한 폭입니다(`fr15_2_12_crossing_collapse_below_keeps_panes_and_sends_nothing`).
17. 속성을 보내지 않은 분할 창은 기존 fr15_2_12_* 테스트를 그대로 통과합니다.
18. 음수와 NaN은 `ProtocolError`를 보내고 속성이 없는 것처럼 그립니다(`fr15_2_12_invalid_collapse_below_is_a_protocol_error`).
19. `CollapseBelow`가 PR-4 프로토콜 벡터에서 Rust와 Kotlin 양쪽으로 같은 바이트로 왕복합니다(`fr15_2_12_collapse_below_round_trips`).

##### 15.2.12.8 열린 질문

- **`Navigation` 서랍의 폭.** macOS의 사이드바는 끌어서 폭을 바꿀 수 있는데, FR-21의 `Navigation` 서랍은 폭을 디자인 시스템이 정하고 끌 수 없습니다. 분할 창과 같은 규칙(끝난 폭을 Host에 보고)을 서랍에도 줄지는 FR-21의 변경이라 이 항목에 넣지 않았습니다. 요청한 앱의 런처가 `Navigation`과 `SplitPane` 중 무엇으로 세션 목록을 그릴지에 따라 필요 여부가 갈립니다.

##### 15.2.12.9 앱이 정하는 쌓기 경계 (이슈 #314,)

develop의 `HostSplitPane.kt`는 이미 자기 폭으로 크기 클래스를 세어 600dp 아래에서 `Stacked`가 됩니다. 이 절은 그 경계를 앱이 정하게 합니다. Ember의 목록/상세 화면은 720dp에서도 두 열이 비좁고, 반대로 어떤 화면은 520dp에서도 두 열을 원합니다.

- **Rust API.** `SplitPane().collapse_below(dp: f32)`. 이름은 dioxus-compose의 `ListDetail collapse_below`와 같습니다. Compose에 같은 개념의 안정 API가 없으므로 개념 이름을 씁니다.
- **와이어.** 새 속성 `CollapseBelow`(f32, dp), 속성 태그 91. 15.2.2의 규칙대로 `SplitPane`의 블록 90-99에서 `Collapsible`(90) 다음 자리입니다. 부르지 않은 분할 창은 보내지 않고 지금과 같습니다. 새 이벤트, 새 명령, 새 진입점이 없습니다. 스키마 해시가 움직입니다.
- **규칙.** `CollapseBelow = N`(N > 0)인 분할 창은 표현을 이렇게 고릅니다.
  - 자기 폭이 N보다 좁으면 `Stacked`입니다. 보이는 칸은 지금처럼 `SelectedIndex`(42)이고, 뒤로 가기와 `OnDismiss`(41)도 15.2.12.4 그대로입니다.
  - 자기 폭이 N 이상이면 쌓지 않습니다. Renderer는 `ComponentRules.splitPane`에 자기 폭의 크기 클래스를 묻되, 그 클래스가 `Compact`이면 `Medium`으로 올려 묻습니다. 그래서 두 열인지 덮기인지는 여전히 디자인 시스템이 답하고(GNOME의 `Overlay`), 옆 칸 `Min`과 본문 최소가 들어가지 않으면 15.2.12.4대로 `Overlay`가 됩니다.
  - 쌓을지 말지는 앱이, 쌓지 않을 때 어떻게 놓을지는 디자인 시스템이 정합니다. 21.2가 Host 분기를 거부한 이유와 충돌하지 않습니다. Host는 폭을 받지도 분기하지도 않고 경계값 하나를 선언할 뿐이며, 측정과 전환은 Renderer 안에서 끝납니다. `LazyGrid`의 `min_column_width`(FR-25)와 같은 종류입니다.
- **폭은 분할 창 자신의 배치된 폭입니다.** 창의 폭이 아닙니다. 15.2.12.7의 5번 기준과 같은 이유입니다.
- **경계를 넘나들어도 칸의 노드는 새로 만들어지지 않습니다**(`movableContentOf`, 21.7의 2번). 사용자가 정한 옆 칸 폭은 쌓였다가 돌아와도 그대로입니다. 경계를 넘는 것은 사용자가 끈 것이 아니므로 `ValueChanged`를 보내지 않습니다.
- `N = 0`은 속성이 없는 것과 같습니다. 음수, NaN, 무한대는 `ProtocolError`이고 프로세스는 죽지 않으며 속성이 없는 것처럼 그립니다.
- **Renderer.** 공유 인터프리터의 `HostSplitPane.kt` 한 곳입니다. `BoxWithConstraints`가 이미 재는 `available`로 위 규칙을 적용하고, `ComponentRules`의 인터페이스는 바뀌지 않습니다. 일곱 시스템 모두 재정의 없이 따릅니다. 데스크톱 세 OS, iOS, Android, Web이 같은 코드입니다.
- 수용 기준은 15.2.12.7의 13-19번입니다.
- 열린 질문. 쌓였는지를 Host가 알아야 하는 화면(쌓였을 때만 자기 뒤로 버튼을 그리는 앱)이 있을 수 있습니다. 지금은 `Modifier::observe_size_every_dp`로 폭을 받아 같은 N과 비교하면 됩니다. 표현 변경 이벤트를 따로 둘지는 사례가 나오면 정합니다.

#### 15.2.2 속성 태그 블록

FR-13.8이 코어 속성 태그를 26까지 썼고, FR-11 확장 예제가 27을 가져갔습니다. 15.2의 새 위젯들은 서로 다른 시점에 구현되므로, 태그가 겹치지 않도록 블록을 미리 나눠 둡니다. 블록 안에서는 앞에서부터 채우고, 남는 자리는 비워 둡니다.

| 위젯 태그 | 속성 태그 블록 |
|---|---|
| 10-17 (`Image` ~ `Divider`) | 28-39 |
| 18-25 (`Card` ~ `Tooltip`) | 40-49 |
| 26-29 (`Canvas` ~ `Dropdown`) | 50-59 |
| 30-32 (`Navigation` ~ `Sheet`) | 60-69 (FR-21) |
| 40 (`Badge`) | 80-89 (15.2.11) |
| 42 (`SplitPane`) | 90-99 (15.2.12) |
| 43 (`CodeEditor`) | 100-109 (FR-38) |

위젯 태그 40부터는 **새 속성이 필요한 위젯 하나마다 열 개짜리 블록 하나**를 엽니다. 블록은 그 시점에 어디서든 쓰인 마지막 속성 태그 뒤의 첫 십 단위에서 시작하고, 예약된 태그는 쓰인 것으로 셉니다(67-74는 제스처, 75는 버튼의 종류, 76은 `Section`). 그래서 70-79는 새 블록으로 열지 않고, 배지가 80을 열었습니다. 두 작업이 어느 순서로 들어오든 겹치지 않게 하려는 것입니다. 열 개로 모자라는 위젯은 그다음 빈 블록을 하나 더 엽니다. 속성이 없는 위젯(`SelectionContainer`, 41)은 블록을 열지 않습니다. 위젯 태그 37-39는 따로 들어오는 `ScrollRow`, `Chip`, `FloatingAction`에 예약되어 있고, 그 위젯들이 새 속성을 필요로 하면 같은 규칙으로 그 시점의 다음 빈 블록을 엽니다.

#### 15.2.3 컨테이너, 오버레이, 탭(태그 18-25)

**새 속성은 셋뿐입니다**: `Open=40`(bool), `OnDismiss=41`(핸들러 id), `SelectedIndex=42`(u32).

**새 이벤트 태그는 만들지 않습니다.** 해제와 탭 선택은 값을 싣지 않는 알림이므로 기존 `Clicked`(이벤트 태그 1)를 각자의 핸들러 id로 보냅니다. 어떤 탭이 선택됐는지는 노드 id가 말해 줍니다.

- **D5**: Dialog의 열림, Menu의 펼침, Tabs의 선택, 스크롤 위치는 전부 Renderer의 상태입니다. Host 속성은 초기값과 바깥에서 들어온 변경을 주고, Renderer는 바뀐 사실만 이벤트로 알립니다. 여는 애니메이션이나 탭 전환이 프레임마다 Rust를 왕복하지 않습니다.
- **자식 규약**: `Menu`는 자식 0이 앵커이고 나머지가 팝업 항목입니다. `Tooltip`은 자식이 앵커이고 설명은 `text` 속성입니다. 설명은 앵커의 경계 바깥에, `Popover`와 같은 자리 계산(FR-77)으로 아래에 놓고, 자리가 없으면 위에 놓습니다. 앵커를 가리면 포인터를 가져가 호버가 끝나고 깜박이기 때문입니다 [leader 승인] (darkpyonix leader, 2026-12-28, #1424). `Tabs`의 자식이 곧 탭이며, 탭 `i`를 고르면 자식 `i`의 `OnClick` 핸들러로 `Clicked`를 보냅니다. `Dialog`, `Card`, `Surface`, `TopAppBar`의 자식은 그대로 내용입니다.
- **역할만 내보냅니다**(FR-14.1): 카드의 배경과 모서리, 대화상자의 스크림과 위치, 메뉴 팝업의 그림자, 탭 인디케이터의 모양, 툴팁의 지연 시간은 전부 디자인 시스템의 규칙입니다. Host가 지정할 속성을 두지 않습니다. Renderer 쪽 확장은 `ComponentRules`에 `container(ContainerRole)`와 `tabs()` 둘을 더하는 것으로 끝나고, 네 번째 디자인 시스템은 여전히 구현 하나입니다.
- **고도**: `Surface`와 `Card`는 `Modifier::Elevation`(FR-13.5)을 그대로 받습니다. 값이 없으면 디자인 시스템이 정한 기본 고도를 씁니다.
- **`LazyRow`**: FR-8의 `item_count`, `item_key`, `on_range_requested`를 그대로 씁니다. 가로 축이라는 것 말고 다른 점이 없어야 하고, 선읽기 버퍼도 같은 이유로 Renderer가 소유합니다.

#### 15.2.4 선택 컨트롤과 표시기(태그 12-17)

`Checkbox=12`, `RadioButton=13`, `Switch=14`, `Slider=15`, `ProgressIndicator=16`, `Divider=17`입니다. 여섯 모두 다른 위젯과 같은 Modifier 11종을 그대로 받습니다.

**새 속성 태그는 다섯입니다.** 15.2.2의 28-39 블록에서 `Image`와 `Icon`이 쓰는 28-31 뒤를 이어 32부터 채웁니다.

| 태그 | 속성 | 값 | 쓰는 위젯 |
|---|---|---|---|
| 32 | `Checked` | bool | `Checkbox`, `RadioButton`, `Switch` |
| 33 | `Steps` | i64 | `Slider`의 양 끝 사이 불연속 지점 개수. 0이면 연속 |
| 34 | `Determinate` | bool | `ProgressIndicator` |
| 35 | `Circular` | bool | `ProgressIndicator` |
| 36 | `Vertical` | bool | `Divider` |

**값과 범위는 새 태그를 따지 않습니다.** `Slider`의 위치와 `ProgressIndicator`의 진행도는 15.2.5가 이미 배정한 `Value`(태그 51)를 쓰고, `Slider`의 양 끝은 `Min`(52)과 `Max`(53)를 씁니다. 같은 개념을 스키마에 두 번 넣지 않는다는 13.1의 규칙이 블록 배정보다 우선합니다. 태그는 하나인데 값의 타입은 위젯이 정합니다. 픽커는 에폭 정수를, 슬라이더는 f32를 담습니다.

`RadioButton`의 선택 여부도 `Checked`를 씁니다. 와이어에서는 "켜져 있는가"라는 bool 하나입니다. `selected`라는 이름은 Compose 관례이므로 rsx 속성 이름으로만 남습니다(PR-7).

`Checkbox`의 혼합 상태는 `Checked`의 세 번째 값이 아니라 Checkbox 전용 속성 `Indeterminate`(태그 216, bool)입니다. 상자의 테두리 색은 `OutlineColor`(태그 217, Paint, Checkbox 전용)입니다. 둘 다 FR-67이 정합니다 `[leader, 2026-11-21]`.

변경 핸들러는 기존 `OnValueChange`(태그 6)를 그대로 씁니다.

- **네 컨트롤 모두 15.2.5의 `ValueChanged`(이벤트 태그 16)를 씁니다.** 토글 셋은 새 상태를 0.0 또는 1.0으로 싣고, `Slider`는 값 자체를 싣습니다. bool을 위해 이벤트를 하나 더 만들면 같은 개념("이 컨트롤의 값이 이렇게 되었다")에 이름이 둘 생기고, 컨트롤이 늘 때마다 또 나눠야 합니다.
- **드래그 중과 누르는 중의 상태는 Renderer가 소유합니다(D5).** 손가락을 따라가는 슬라이더 위치와 토글의 전환 애니메이션이 프레임마다 경계를 넘지 않습니다. `Checked`와 `Value`는 그 상태의 시작값이고 바깥에서 들어온 변경을 전달하는 통로입니다.
- **역할만 내보냅니다**(FR-14.1). 체크 표시의 모양과 크기, 스위치가 리플을 내는지 눌린 동안 흐려지는지, 트랙과 엄지의 치수, 부정형 표시기가 도는 속도, 구분선의 두께와 색은 전부 디자인 시스템의 규칙입니다. Host가 지정할 속성을 두지 않습니다. Renderer 쪽 확장은 `ComponentRules`에 `controls()` 하나를 더하는 것으로 끝나고, 일곱 번째 디자인 시스템은 여전히 구현 하나입니다.
- `ProgressIndicator`는 `determinate`가 거짓이면 `Value`를 읽지 않습니다. `circular`는 모양을 고르는 것이지 치수를 정하는 것이 아닙니다.
- `Divider`는 `vertical`이 정하는 축 말고는 아무것도 싣지 않습니다.

**Material 3는 `androidx.compose.material3`가 그립니다.** 나머지 시스템은 우리 드로잉입니다.

그 라이브러리는 이미 Renderer의 의존성입니다(FR-11의 확장 예제가 씁니다). Material 3 컨트롤을 손으로 다시 그리면 리플, 상태 레이어, 접근성 시맨틱, 최소 터치 영역, 모션을 전부 따라 만들어야 하고, 그렇게 만든 것은 자신이 따른다고 주장하는 명세와 반드시 어긋나기 시작합니다. 스펙을 그대로 구현한 것이 이미 있는데 흉내를 유지보수할 이유가 없습니다. Cupertino와 Fluent에는 그런 라이브러리가 없으므로 우리가 그립니다.

이것이 15.1의 기준과 충돌하지 않습니다. 15.1은 **코어 어휘에 무엇을 넣을지**의 기준입니다. 여섯 컨트롤은 세 시스템 모두에 대응물이 있으므로 그 시험을 이미 통과했고, 통과한 위젯을 어느 시스템에서 무엇으로 그리는지는 그 시스템의 규칙입니다. Cupertino가 Material을 흉내 내는 스킨이 되는 경우가 15.1이 막으려는 것이고, Material이 Material로 그려지는 것은 그 반대입니다.

**그래서 `ComponentRules`가 답하는 것이 둘입니다.**

- `controls()`는 **치수와 색**을 답합니다(`ControlsStyle`). 우리 드로잉이 읽습니다.
- `controlWidgets`는 **누가 그리는지**를 답합니다. 기본값이 `controls()`에서 그리는 구현이므로, 일곱 번째 디자인 시스템은 여전히 `controls()` 하나만 구현하면 되고 이 속성은 건드리지 않습니다. Material 3만 이 기본값을 덮는 유일한 arm입니다.

두 갈래로 나눈 이유는 기본값이 없으면 새 시스템마다 컨트롤 여섯 개의 컴포저블을 처음부터 쓰게 되기 때문입니다. 그것은 "디자인 시스템 하나 = 구현 하나"라는 FR-14.2의 계약을 깨뜨립니다.

**FR-11의 `LinearProgressIndicator`(태그 100)와는 다른 위젯입니다.** 그쪽은 확장 메커니즘이 동작한다는 것을 보이는 예제입니다. 가로 막대만 있고, 결정형만 있고, 어느 디자인 시스템이 켜져 있든 Material 3로 그려지며, 코어가 아니라 확장 태그 블록에 있습니다. 여기의 `ProgressIndicator`(태그 16)는 코어 어휘이고, 결정형과 부정형을 모두 그리며, `circular`로 막대와 링을 고르고, 생김새는 활성 디자인 시스템이 정합니다. 둘 다 남깁니다. 예제를 지우면 FR-11이 보여주는 것이 없어지고, 예제를 코어로 승격하면 확장 태그 블록을 실제로 쓰는 코드가 저장소에서 사라집니다.

**진행 표시기의 색상 지정**(이슈 #540). `ProgressIndicator`는 `color(Paint)`와 `track_color(Paint)`를 받습니다. 지정하지 않으면 활성 디자인 시스템의 강조색(표시기)과 보조 표면색(트랙)으로 그려지고, 지정하면 해당 `Paint`로 그려집니다(기존 속성 `PropertyKind::Color`, `PropertyKind::TrackColor` 사용).
- 수용 기준: `ProgressIndicator`가 `color`와 `track_color`를 지정하면 해당 속성을 보내고, 지정하지 않으면 보내지 않습니다(`fr15_progress_indicator_sends_color_and_track_color`, `fr15_progress_indicator_without_colors_sends_neither`, `fr15_indeterminate_progress_indicator_sends_color_and_track_color`).
- 수용 기준: Kotlin 렌더러가 지정된 색상으로 표시기와 트랙을 그리고, 미지정 시 디자인 시스템 기본값을 씁니다(`fr15_progress_indicator_draws_named_colors`).

#### 15.2.5 값 변경 이벤트 (`ValueChanged`, 태그 16)

값을 가진 위젯이 하나의 이벤트를 공유합니다. 픽커 3종(DatePicker, TimePicker, Dropdown), 그리고 15.2.4의 `Checkbox`, `RadioButton`, `Switch`, `Slider`가 씁니다.

```
tag 16, 24바이트: node_id: u32, handler_id: u64, value: f64
```

**`f64` 하나로 통일합니다.** 픽커는 정수(에폭 일수, 자정 기준 분, 선택 위치)를 보내고 Slider는 연속값을 보내는데, `f64`는 2^53까지의 정수를 오차 없이 표현하므로 양쪽이 한 타입에 들어갑니다. 이벤트 종류를 둘로 나누면 같은 개념에 이름이 둘 생기고, 위젯이 늘 때마다 또 나눠야 합니다.

- **사용자 코드는 `f64`를 보지 않습니다.** `DatePicker`의 `on_change`는 `EventHandler<i64>`이고, `Slider`는 `EventHandler<f32>`입니다. 변환은 컴포넌트가 합니다. 와이어 표현이 하나라고 해서 API까지 하나여야 하는 것은 아닙니다.
- 토글도 같은 이벤트를 씁니다. 꺼짐이 0.0, 켜짐이 1.0입니다. `Checkbox`의 `on_change`는 `EventHandler<bool>`이고, 변환은 컴포넌트가 합니다.
- 속성 쪽도 같습니다. `PropertyKind::Value`는 하나이고, 값의 해석은 위젯이 정합니다.

#### 15.3 넣지 않는 것

| 제외 | 이유 |
|---|---|
| ~~`Chip`, `FAB`~~ | **철회했습니다.** 15.1이 묻는 것은 이름이 아니라 개념이고(21.1이 같은 실수를 한 번 바로잡았습니다), 둘 다 여섯 시스템에 대응물이 있습니다. 칩은 고르거나 거르는 작은 토큰이고, 떠 있는 기본 동작 버튼은 iOS에서 바 위의 큰 동작 버튼입니다. FR-15.2 어휘로 편입합니다 |
| ~~`NavigationBar`, `NavigationRail`, `BottomSheet`~~ | **철회했습니다.** 위젯 이름이 아니라 개념을 기준으로 다시 따져 보니 여섯 시스템 모두에 있습니다. FR-21이 코어 어휘로 편입합니다 |
| `Grid` | 별도 요구사항으로 분리했고, 그 요구사항이 FR-25입니다. 1.0 범위 안입니다 |
| `RichText`, 마크다운 | 별도 요구사항으로 분리했고, 그 요구사항이 FR-26입니다. 1.0 범위 안입니다 |
| 파일 드래그 앤 드롭 | 별도 요구사항으로 분리했고, 그 요구사항이 FR-27입니다. 포인터 드래그 자체는 FR-18입니다 |

#### 15.4 수용 기준

- 32개 위젯 각각이 세 디자인 시스템에서 렌더링되고, `DesignShowcase`에 나타납니다.
- `DatePicker`가 세 시스템에서 **서로 다른 고르기 방식**으로 나타납니다. 같은 모양을 세 번 그린 것이면 실패입니다.
- 위젯을 추가해도 `DesignSystem` enum과 규칙 테이블 외에는 바뀌지 않습니다(FR-14.2 회귀 검사).
- 각 위젯에 프로토콜 왕복 테스트가 있습니다(PR-4 벡터).

### FR-16 에셋 전달 (`Agreed`)

`Image`와 `Icon`은 리소스가 경계를 넘어야 합니다. 13.7에서 "별도 요구사항으로 분리"한 그 프로토콜입니다.

#### 16.1 제약

PR-4의 고정 레이아웃 레코드에는 이미지 바이트가 들어가지 않습니다. 그리고 PR-1의 동기 경계는 배치를 호출 스택 안에서 소비하므로, 배치가 가리키는 포인터는 호출이 끝나면 무효입니다. 이미지는 프레임보다 오래 살아야 합니다.

#### 16.2 설계: 에셋 핸들

1. Host가 `RegisterAsset` 명령으로 에셋을 등록합니다. 레코드는 `(asset_id: u32, kind: u16, offset: u32, length: u32)`이고, 바이트는 배치의 문자열 영역과 같은 방식으로 레코드 뒤에 놓입니다(PR-4 그대로).
2. Renderer는 **그 호출 안에서 바이트를 복사해** 자기 캐시에 `asset_id`로 보관합니다. 이미지 디코딩은 Renderer가 합니다. 복사는 등록 시점 1회뿐이고 프레임마다 일어나지 않으므로 NFR-9의 프레임 예산 밖입니다.
3. `Image`와 `Icon` 위젯은 `asset_id`만 속성으로 받습니다. 고정 레이아웃이 유지됩니다.
4. `ReleaseAsset(asset_id)`로 캐시에서 내립니다. Host가 소유권을 갖습니다.
5. 등록되지 않은 `asset_id`는 `ProtocolError`입니다(NFR-7). 프로세스를 중단시키지 않습니다.
6. **프로그램에 들어 있는 글꼴은 복사하지 않고 제자리에서 읽습니다** (NFR-3, [leader 승인] (darkpyonix leader, 2026-12-28, #1376)). 명령 `RegisterStaticFont`(명령 태그 50)는 24바이트 고정 레코드(`tag=50, len=24`)이고, 머리 4바이트 뒤에 `asset_id: u32@4`, `address: u64@8`, `length: u32@16`, `reserved: u32@20`(0이어야 합니다)이 옵니다. 캐시, id, `ReleaseAsset`의 규칙은 `RegisterAsset`과 같습니다.
   - **형이 `&'static [u8]`인 글꼴 파일만 이 길로 갑니다.** 명령에 담는 값을 `'static` 바이트에서만 만들 수 있게 하여 컴파일러가 지킵니다. 실행 중에 읽거나 만든 바이트(`register_owned`), 글꼴이 아닌 에셋, 글꼴 목록은 지금처럼 `RegisterAsset`으로 가고 Renderer가 복사합니다.
   - **macOS, Linux, Windows의 Renderer가 제자리에서 읽습니다.** iOS, Android, 웹의 Host는 이 명령을 보내지 않고, 그 Renderer는 이 명령을 받으면 `ProtocolError`로 답합니다. 그쪽 글꼴 로더는 파일을 자기 메모리로 읽으므로 얻는 것이 없습니다. 이 문서에서 글꼴이 `RegisterAsset`으로 간다고 적은 곳(FR-16.4, FR-48)은 위의 세 Host에서 `RegisterStaticFont`로 읽습니다.
   - Renderer는 등록할 때 글꼴의 표를 읽으려고 파일을 한 번 훑으며, 그때 만든 사본은 가지고 있지 않습니다. `ReleaseAsset`이나 같은 id의 재등록 뒤에는 그 주소에서 새로 읽지 않습니다. 놓은 글꼴을 이름으로 쓰는 글꼴 목록이 남아 있으면 그 목록이 놓일 때까지는 읽을 수 있습니다(`RegisterAsset`의 사본과 같습니다). 이미 만든 typeface는 주소를 계속 볼 수 있고, `'static`이므로 안전합니다.

- `kind`: `Png=1, Jpeg=2, Svg=3, VectorIcon=4`. Renderer가 해석할 수 없는 종류는 `ProtocolError`입니다.
- **시스템 아이콘 이름을 보내는 경로는 두지 않습니다.** 이름을 보내면 존재 검증이 런타임으로 밀리고, 폰트 패밀리를 뺀 이유(13.7)와 같은 문제가 생깁니다. 디자인 시스템별 기본 아이콘 세트는 Renderer 번들이 소유하고, `VectorIcon` 종류가 그 세트의 **역할**(`Back`, `Close`, `Search` 등 닫힌 enum)을 가리킵니다. 그래야 Cupertino에서는 SF Symbols 모양, Material에서는 Material Symbols 모양이 나옵니다.

#### 16.3 수용 기준

- PNG 1장을 등록하고 `Image`로 그린 뒤 해제하면, 해제 후 같은 `asset_id` 사용이 `ProtocolError`가 됩니다.
- 등록은 프레임당 0회인 정상 경로에서 스틸 프레임 할당이 0입니다(NFR-9).
- `'static` 글꼴의 배치에는 주소와 길이만 있고 파일의 바이트가 없습니다(`nfr3_a_static_font_is_sent_by_address`). 소유한 글꼴의 배치에는 바이트가 있습니다(`nfr3_an_owned_font_is_still_copied`). 소유한 바이트로 `RegisterStaticFont`를 만드는 코드는 컴파일되지 않습니다(`StaticBytes`의 `compile_fail` 문서 시험).
- Renderer는 주소의 글꼴을 사본 없이 읽습니다(`nfr3_a_font_sent_by_address_is_read_in_place`). 해제하거나 같은 id로 다시 등록한 뒤에는 앞의 주소에서 읽지 않습니다(`nfr3_a_released_font_is_not_read_from_its_address_again`, `nfr3_a_font_registered_again_is_read_from_its_new_address`).
- 같은 `VectorIcon` 역할이 세 디자인 시스템에서 각 시스템의 아이콘으로 그려집니다.

#### 16.3-2 `Image`의 `content_scale` (소유자 승인 2026-10-25, 이슈 #96)

`Image`는 상자 안에 그림을 놓는 방식을 속성으로 받습니다. 속성 `ContentScale`, 태그 37(15.2.2의 28-39 블록에서 `Divider`의 `Vertical`=36 다음)이고 값은 `u32`입니다: `Fit=1`, `Crop=2`, `FillBounds=3`. 보내지 않거나 0이면 `Fit`입니다(지금의 동작). 각각 Compose의 `ContentScale.Fit`, `Crop`, `FillBounds`에 대응합니다. `FillBounds`는 가로세로 비율을 무시하고 상자를 채우며, CSS `object-fit: fill`에 필요합니다. 모르는 값은 `ProtocolError`이고 `Fit`으로 그립니다. 수용 기준: 가로세로 비가 다른 상자에서 `FillBounds`의 그림이 상자를 빈틈없이 채우고, 보내지 않은 `Image`는 이전과 픽셀이 같습니다. 루트에 `width`와 `height`가 있는 SVG는 뺍니다(#1307, 16.3-3)(fr16_image_content_scale_fill_bounds_stretches).

#### 16.3-3 `Image`의 크기 ([leader 승인] (darkpyonix leader, 2026-12-26, #1307))

`Image`는 수정자가 정하지 않은 변의 크기를 그림에서 얻습니다. 그림의 원래 크기는 비트맵의 1픽셀, SVG의 1단위를 1dp로 셉니다. SVG는 루트의 `width`와 `height`가 둘 다 수나 `px`이면 그 값, 아니면 `viewBox`의 크기입니다.

- 한 변만 정해지면 다른 변은 그림의 비율을 따릅니다. 수정자의 최소와 최대는 그대로 지킵니다.
- 두 변이 모두 정해지지 않으면 원래 크기입니다. 자리가 모자라면 비율을 지키며 줄입니다.
- 두 변이 모두 정해지면 그 크기입니다. 원래 크기가 없는 SVG는 수정자가 정한 크기만 씁니다.

`Fit`은 SVG 루트에 `width`와 `height`가 있어도 상자에 맞춰 줄이거나 키웁니다.

수용 기준: fr16_image_with_a_free_side_takes_it_from_the_proportions, fr16_image_with_no_size_takes_its_own, fr16_svg_with_its_own_size_fits_its_box.

#### 16.3-4 `Image`의 `on_error` ([leader 승인] (darkpyonix leader, 2026-12-28, #1399 #1584; 기준 문장 2026-12-28, #1399))

`Image`는 이름으로 쓴 그림을 그릴 수 없을 때 `on_error`로 알립니다. 값은 이유 코드와 로그용 문구입니다.

- 이유는 셋입니다. `Unreadable=1`: 파일이 손상되었거나, 등록한 종류와 내용이 다르거나, 읽지 않기로 한 SVG입니다. `TooLarge=2`: 그림의 픽셀 수가 한도를 넘습니다. `Unsupported=3`: 이 Renderer나 플랫폼이 읽지 못하는 종류입니다.
- 한도는 100,000,000픽셀이고 모든 플랫폼에서 같습니다. 시작값이며, 잰 값이 아닙니다. Renderer는 머리글의 크기로 판단하고, 넘으면 픽셀을 풀지 않습니다.
- 등록이 `Image`보다 먼저여도 알립니다. Renderer는 거절한 id의 이유를 해제나 재등록까지 기억합니다. 한 노드에 한 등록마다 한 번 알립니다. 브라우저처럼 나중에 읽는 곳에서는 읽기가 실패한 때에 알립니다.
- 그림을 그린 경고(PNG 종류로 등록한 JPEG 등)와, 재생 중에 다음 장면을 읽지 못해 마지막 장면이 남은 경우는 알리지 않습니다. 등록하지 않았거나 해제한 id는 지금처럼 `ProtocolError`입니다.
- `ProtocolError`는 지금처럼 함께 옵니다. `on_error`가 없는 `Image`의 동작은 바뀌지 않습니다.
- 와이어: 속성 `OnImageError`(핸들러 id), 이벤트 `ImageError`(28바이트, `MediaError`와 같은 배치), 열거형 `ImageErrorCode`. 태그는 구현할 때의 다음 빈 번호입니다.

수용 기준:
- 잘린 WebP와 256단보다 깊은 SVG는 `Unreadable`이 한 번 옵니다(`fr16_image_error_unreadable`).
- 머리글이 한도를 넘는 PNG와 GIF는 픽셀을 풀지 않고 `TooLarge`가 옵니다(`fr16_image_error_too_large`).
- 이미 거절된 id를 나중에 쓰는 두 번째 `Image`도 자기 `on_error`를 받습니다(`fr16_image_error_reaches_a_later_image`).
- 종류가 다르지만 그려진 PNG와 JPEG에서는 오지 않습니다(`fr16_image_warning_is_no_error`).

#### 16.3-5 큰 그림을 그릴 크기로 풀기 ([leader 승인] (darkpyonix leader, 2026-12-28, #1402))

4,000,000픽셀이 넘는 정지 그림은 등록할 때 머리글만 읽고, 처음 배치할 때 그릴 크기에 맞춰 풉니다. 이보다 작은 그림은 지금처럼 등록할 때 풉니다.

- 한 변을 1, 1/2, 1/4, 1/8로 줄인 것 가운데, 그릴 크기보다 작지 않은 가장 작은 것으로 풉니다. 배치의 크기는 줄이지 않은 원래 크기로 정합니다(16.3-3).
- 그림이 더 크게 그려지면 더 큰 것으로 다시 풉니다. 새것이 준비될 때까지 앞의 것을 그립니다. 작아졌을 때는 다시 풀지 않습니다.
- 풀기는 작업 스레드에서 한 번에 한 장씩 합니다. 처음 풀릴 때까지 그림의 자리는 비어 있습니다. 브라우저에는 작업 스레드가 없어 화면 스레드에서 풉니다.
- 손상된 파일은 처음 풀 때 알게 되고, 그때 `ProtocolError`와 `on_error`의 `Unreadable`이 옵니다. 한 번도 그리지 않은 그림의 손상은 알리지 않습니다. 다시 풀다가 실패하면 앞의 그림이 남고 `ProtocolError`만 옵니다.
- `Image`, 아이콘, 동영상의 포스터에 적용합니다. 브러시와 마스크는 그림을 원래 크기의 타일로 쓰므로 전체를 풉니다. 창 아이콘은 플랫폼이 말한 크기로 풉니다.
- AVIF는 크기와 회전을 풀어야 알 수 있어, 등록할 때 전체를 풀고 처음 그릴 때 줄입니다. 움직이는 그림은 지금과 같습니다.

수용 기준:
- 큰 JPEG와 WebP를 작게 그리면 줄어든 픽셀만 남고, 크게 그리면 다시 풉니다(`fr16_a_large_picture_is_read_at_the_size_it_is_drawn`).
- 회전 정보가 있는 JPEG가 줄여 풀어도 바로 섭니다(`fr16_a_large_turned_photo_stands_upright`).
- 손상된 큰 그림은 `Unreadable`이 한 번 옵니다(`fr16_image_error_of_a_large_picture`).
- 푸는 동안 화면 스레드는 프레임을 계속 그립니다(`nfr9_a_large_picture_is_read_off_the_ui_thread`).
- 사진 여러 장이 있는 화면의 메모리를 바꾸기 전과 뒤에 잽니다. 아직 재지 않았습니다.

#### 16.4 애플리케이션이 등록하는 경로

16.2는 배치에 무엇이 실리는지를 정하지만, 그 레코드를 만들 수 있는 것은 `Host`뿐이었습니다. `Host`는 경계 객체이고 사용자 코드는 경계 함수를 부르지 않으므로(PR-3), `Image`는 와이어에도 위젯 목록에도 있는데 애플리케이션이 쓸 방법이 없었습니다. 통합 샘플 일곱 개의 그림이 전부 단색 사각형인 이유가 이것이고, 그 사실이 샘플 주석에 "그릴 수 없다"고 여러 번 적혀 있었습니다. 위젯이 있는데 부를 수 없으면 요구사항이 절반만 구현된 것입니다.

메시지(FR-22)와 같은 모양으로 해결합니다. 새 경계 진입점은 없습니다.

```rust
static HERO: &[u8] = include_bytes!("../assets/hero.svg");
rsx! { Image { asset_id: asset(AssetKind::Svg, HERO), height: 240.0 } }
```

1. `asset(kind, bytes)`는 등록을 스레드 로컬 큐에 넣고 id를 돌려줍니다. Host는 그 호출이 만드는 배치에 `RegisterAsset`을 실어 보냅니다. 메시지와 같은 경로이므로 경계 모델(PR-1)은 그대로입니다.
2. `bytes`는 `&'static [u8]`입니다. `include_bytes!`로 실행 파일에 들어간 바이트가 보통의 경우이고, `'static`이면 등록이 어느 프레임에 실리든 포인터가 유효합니다.
3. **같은 바이트를 다시 부르면 같은 id가 나오고 두 번째 등록은 큐에 들어가지 않습니다.** 컴포넌트 본문에서 매 렌더 부르는 것이 자연스러운 쓰기이므로, 중복 제거가 없으면 프레임마다 같은 그림이 다시 등록되고 NFR-9의 스틸 프레임 할당 0이 깨집니다.
   - **주소를 먼저 보고, 빗나가면 내용을 봅니다.** 주소 비교가 거의 항상 답이고 비교 한 번이면 끝납니다. 내용 비교가 필요한 이유는 같은 파일이 두 주소로 도착할 수 있기 때문입니다. 참조를 담은 `const`는 쓰는 자리마다 인라인되고 자리마다 별도 할당을 받을 수 있어서, `const` 배열로 쓴 카탈로그는 한 파일에 대해 두 개의 포인터를 내놓습니다. 실제로 팟캐스트 샘플이 커버 하나를 두 개의 id로 두 번 등록했습니다. 내용 비교는 주소가 빗나갔을 때만 돌고, 그것은 새 그림 하나당 한 번이며 정상 프레임에서는 일어나지 않습니다.
4. id는 1부터 Host가 나눠 줍니다. 애플리케이션이 숫자를 고르지 않으므로 두 화면이 같은 id를 쓰는 일이 생기지 않습니다.
5. 새 `Host`가 스레드를 넘겨받으면 큐와 id가 비워집니다. 새 Renderer의 캐시는 비어 있으므로, 이전 Host가 나눠 준 id를 그대로 쓰면 등록되지 않은 id가 됩니다.
6. 레코드 순서는 문제가 되지 않습니다. Renderer는 배치 전체를 적용한 뒤에 그리므로, 같은 배치 안에서 `RegisterAsset`이 그것을 쓰는 노드보다 뒤에 있어도 그릴 때는 이미 캐시에 있습니다.
7. **놓을 생각으로 등록하는 곳은 `asset::hold(kind, bytes)`로 등록하고, 돌려받은 `AssetHold`를 쥐고 있는다.** `[leader 승인]` (darkpyonix leader, 2026-12-28, #1381) id는 `AssetHold::id()`로 읽는다. 이미 등록된 바이트면 같은 id를 주고, 아니면 새로 등록한다. 복제하면 쥔 곳이 하나 늘고, 버리면 하나 준다. 마지막 것을 버리면 `ReleaseAsset`이 다음 배치에 한 번 나간다. `asset`과 `register_owned`로 한 등록은 지금처럼 `release_asset`이나 `release_owned`를 부를 때까지 남는다. 같은 바이트를 쥔 곳이 있으면 그 호출은 그 등록의 몫만 끝내고, 그림은 마지막으로 쥔 곳이 버릴 때 놓인다. `asset`과 `register_owned`를 부른 횟수는 세지 않는다. 매 렌더 부르는 것이 바른 쓰기이기 때문이다. 새 레코드는 없다.

수용 기준:
- `asset(...)`을 부른 컴포넌트의 첫 배치에 `RegisterAsset`이 한 건 있고, 같은 바이트를 여러 번 불러도 한 건입니다. 같은 내용이 서로 다른 두 주소로 도착해도 한 건입니다.
- 같은 화면의 두 번째 프레임에는 `RegisterAsset`이 없습니다.
- 두 개의 다른 바이트는 서로 다른 id를 받습니다.
- 새 `Host`에서 같은 화면을 다시 만들면 `RegisterAsset`이 다시 나갑니다.
- 두 곳이 같은 바이트를 등록하고 하나가 놓아도 다른 하나는 보인다. 둘 다 놓으면 `ReleaseAsset`이 한 번 나간다(`fr16_4_two_places_with_the_same_bytes_each_keep_them`).
- 쥔 채로 새 Renderer가 시작되면 같은 id로 다시 등록된다(`fr16_4_a_held_picture_is_sent_to_a_new_renderer_under_its_id`).

#### 16.6 Lottie 애니메이션 (`미결`, 결정 전)

**결정되지 않았습니다.** 여기 적는 것은 필요해졌을 때 다시 조사하지 않기 위한 재료이고,
"넣지 않는다"는 결론이 아닙니다. 판단 없이 제외해 두었다가 전부 철회한 일이 2026-09-23에
있었으므로, 안 하기로 정한 것과 아직 정하지 않은 것을 구분해서 적습니다.

**직접 구현하지 않습니다.** Lottie는 After Effects의 기능을 따라가는 큰 포맷이고, 15.2가
Material 3 컨트롤에 대해 적어 둔 것이 그대로 적용됩니다. 스펙을 구현한 것이 이미 있는데
흉내를 유지보수할 이유가 없고, 그렇게 만든 것은 따른다고 주장하는 명세와 반드시 어긋나기
시작합니다.

**skottie도 쓰지 않습니다.** Skia의 Lottie 재생기이고 skiko 안에 들어 있어서 데스크톱과
iOS와 웹에서는 바로 닿지만, **Android는 skiko를 쓰지 않습니다.** 우리 Android 렌더러는
androidx Compose이고 거기에는 skottie가 없습니다. 플랫폼 셋은 이렇게, 하나는 저렇게 그리는
구현은 같은 선언이 플랫폼마다 다른 코드로 그려지는 것이고, 그것이 어긋나기 시작하면 찾기
어려운 자리에서 어긋납니다.

**Compose Multiplatform용 Lottie 라이브러리를 씁니다.** Compottie가 2.0부터 순수 Kotlin
렌더러이고(기존 재생기를 감싸는 것이 아니라 자체 구현입니다), 브리지가 없으므로 Compose가
도는 곳이면 전부 같은 코드로 그립니다. 우리 Android 경로를 포함합니다. 2026-09-23 기준 그
렌더러는 실험 단계라고 저자가 밝히고 있으므로, 채택 시점에 그 상태를 다시 확인해야 합니다.

**설계는 이미 정해진 것들의 조합입니다.**

- **Lottie는 위젯이 아니라 에셋입니다.** `AssetKind`에 값을 하나 더하고 JSON(또는 dotLottie)
  바이트를 등록해 id로 참조합니다. `Png`, `Svg`와 같은 부류이고 새 전달 수단이 필요 없습니다.
  태그는 추가 전용이므로 나중에 더하는 데 제약이 없습니다.
- **재생 상태는 Renderer가 소유합니다(D5).** Host가 말하는 것은 "이 에셋을, 반복 여부와 속도와
  함께, 재생하거나 멈춘다"까지입니다. 현재 프레임이 경계를 넘나들면 프레임마다 경계 호출이
  생기고 PR-1과 NFR-9이 같이 무너집니다. 끝났다는 것만 이벤트로 올라옵니다. Dialog의 열림과
  Tabs의 선택이 이미 같은 규칙입니다.
- **Android에서는 좌표로 선언합니다.** 남의 라이브러리를 Maven 좌표로 말하는 것은 PR-5가 이미
  Compose에 대해 하는 일입니다.

**정해야 하는 것은 비용입니다.**

처음 이 항목을 적을 때 skottie 아카이브 8.6MB(`libskottie.a` 4.7MB + `libsksg.a` 3.9MB,
2026-09-23 실측)를 비용으로 적었는데, **그것은 틀린 계산이었습니다.** 순수 Kotlin 라이브러리를
쓰면 그 아카이브는 필요하지 않습니다. 실제 비용은 그 라이브러리의 Kotlin 코드가 이미지에서
차지하는 크기이고, native-image의 도달 분석이 적용되므로 훨씬 작습니다. 다만 **아직 재지
않았습니다.**

렌더러는 애플리케이션마다 빌드되는 것이 아니라 미리 만들어 배포하는 아티팩트 하나이므로,
코어에 넣으면 Lottie를 쓰지 않는 애플리케이션도 그만큼을 냅니다. FR-11의 확장 패키지로 빼도
같습니다. 확장도 결국 같은 렌더러 바이너리에 들어갑니다. 그 크기를 재고 나서 판단합니다.

**지금 상태**: 아무도 요청한 적이 없고, 라이브러리를 넣었을 때 이미지가 얼마나 커지는지 재지
않았습니다. 요청이 오면 그 숫자부터 잽니다.

#### 16.5 버튼도 아이콘 역할을 답니다 (`Agreed`)

FR-22의 참조 화면 네 개가 전부 같은 자리에서 막혔습니다. Windows 계산기의 햄버거와 기록,
iOS 메모의 뒤로·실행 취소·공유·더 보기·완료, Gemini의 새 대화와 접기, 할 일 목록의 필터.
**참조의 막대는 전부 아이콘 버튼입니다.** 그런데 지금 애플리케이션 코드는 아이콘을 놓을 수
없습니다. `Icon` 위젯은 Host가 등록한 `asset_id`만 받고, `IconRole`은 `NavigationItem`을
통해서만 트리에 닿습니다. 그래서 샘플들은 막대에 글자 버튼을 늘어놓았고, 좁은 창에서는 그
글자들이 서로를 밀어냅니다.

- **새 속성도 새 위젯도 필요 없습니다.** `PropertyKind::Icon`(태그 60)은 이미 있고 `IconRole`
  태그를 싣습니다. `Button`이 그 속성을 달 수 있게 하는 것이 전부이고, 경계도 스키마 해시도
  움직이지 않습니다.
- **아이콘은 뜻이지 그림이 아닙니다**(16.2). `Button`이 싣는 것은 `IconRole`이고, 어느 시스템의
  어떤 글리프가 그려지는지는 Renderer가 정합니다.
- **글자는 버튼의 이름으로 남습니다.** 아이콘과 글자가 같이 있으면 둘 다 그려지고, 글자가 비면
  아이콘만 그려집니다. 글자가 빈 버튼의 이름은 아이콘 역할이 되므로, 보조 기술에 이름 없는
  버튼이 남지 않습니다.
- 수용 기준
  1. `icon`만 단 `Button`이 그 디자인 시스템의 글리프 하나로 그려지고, 같은 선언이 시스템을
     바꾸면 다른 글리프가 됩니다.
  2. `icon`과 `text`를 함께 단 `Button`은 둘 다 그립니다.
  3. 글자가 빈 아이콘 버튼도 접근성 이름을 갖습니다.

**샘플 참조의 아이콘 역할** (이슈 #539, #602; [leader, provisional], 2026-11-15). 참조 화면에서 확인한 뜻을 `IconRole`에 추가합니다. 기존 태그 1–21은 그대로 두고 다음 태그를 끝에 추가합니다: `Lock=22`, `Favorite=23`, `Book=24`, `Play=25`, `Shuffle=26`, `ExpandMore=27`, `Person=28`, `Clock=29`, `Tune=30`, `Chat=31`, `Star=32`, `Bag=33`, `Bell=34`, `Share=35`, `Language=36`, `CompactOverlay=37`, `Calculator=38`. `CompactOverlay`는 계산기의 축소 오버레이, `Calculator`는 계산기 모드 선택입니다. `Favorite`은 하트, `Star`는 별입니다.

수용 기준:
1. 각 역할이 서로 다른 고정 태그로 인코딩·디코딩되며 기존 태그와 미지의 태그 동작이 변하지 않습니다.
2. 일곱 디자인 시스템 모두 각 역할에 알아볼 수 있는 아이콘을 그리며, 버튼과 탐색 항목에서 빈 글리프로 남지 않습니다. 각 시스템의 크기·선 두께·끝 모양과 색을 따릅니다.
3. iOS 시스템 탭 막대도 각 역할을 시스템 심볼로 변환합니다. 아이콘 버튼은 빈 글자일 때도 역할에 맞는 접근성 이름을 갖습니다.
4. 가벼운 테마와 어두운 테마에서 전 역할을 검사하고, 계산기와 팟캐스트 참조에 필요한 역할을 각 화면이 사용할 수 있습니다.

**삭제 아이콘 역할** (이슈 #593). 지우는 동작의 뜻 `Delete=40`을 `IconRole` 끝에 추가합니다. 기존 태그 1–39(`Refresh=39`까지)는 그대로입니다. 그림은 휴지통이고, iOS 시스템 심볼은 `trash`입니다. 목록 행, 메일, 파일 관리자처럼 지우는 동작이 있는 화면이 글자 대신 이 뜻을 보냅니다.

수용 기준:
1. `Delete`가 태그 40으로 인코딩·디코딩되며 기존 태그와 미지의 태그 동작이 변하지 않습니다(fr16_sample_icon_roles_have_stable_tags_and_reach_buttons).
2. 일곱 디자인 시스템 모두 `Delete`에 휴지통 아이콘을 그리며, 글자가 빈 아이콘 버튼도 빈 글리프로 남지 않고 접근성 이름을 갖습니다(fr16_sample_roles_have_artwork_in_every_system_and_scheme, fr16_sample_icon_buttons_draw_and_have_accessible_names).
3. iOS 시스템 탭 막대는 `Delete`를 `trash` 심볼로 변환합니다.
4. `samples/minimal`의 삭제 동작은 "Delete" 글자 대신 빨간 사각형(`palette::DELETE`) 위의 흰 `Delete` 아이콘으로 그려집니다.

**SVG 에셋 아이콘**(이슈 #303). `Icon::asset(AssetId)`(속성 `IconAsset`, 속성 태그 205): FR-16의 SVG 에셋을 아이콘 자리에 그리고, 아이콘의 색(역할 또는 `color`)으로 칠합니다. 채움과 선의 색을 그 색으로 바꾸고 알파는 유지합니다. 아이콘 크기 규칙은 `IconRole` 아이콘과 같습니다. 수용 기준: 검은 선의 SVG를 `ColorRole::Primary` 아이콘으로 그리면 선 픽셀이 Primary 색이고, 밝음과 어두움에서 각각 그 색입니다(fr16_icon_asset_takes_the_icon_tint).

#### 16.8 WebP, GIF, AVIF 그림 (`Agreed`, `[leader, 2026-12-04, 이슈 #1167]`)

웹에서 받는 그림의 대부분은 PNG와 JPEG가 아니라 WebP, GIF, AVIF다. 새 위젯은 없다. 16.2의 `RegisterAsset`과 `Image`, 16.4의 `asset`과 `register_owned`를 그대로 쓰고 `AssetKind`에 값을 더한다. **한 선언이 모든 대상에서 같은 그림을 그린다.** 어느 형식도 어느 대상에서 "읽을 수 없음"으로 끝나지 않는다.

1. **새 종류.** `Webp=8`, `Gif=9`, `Avif=10`(7은 `Bytes`에 예약되어 있다). Renderer는 셋을 `Png`, `Jpeg`와 같은 래스터 그림으로 읽는다. `Image`와 이미지 브러시(`Brush`)에 쓸 수 있다. `Icon::asset`은 지금처럼 SVG만 받는다.
2. **종류는 약속이다.** 바이트의 머리(`RIFF....WEBP`, `GIF87a`/`GIF89a`, `ftyp` 상자의 `avif`/`avis`)가 종류와 다르면 `TableError.UNREADABLE_ASSET`이고 그 id는 등록되지 않는다. 해독기가 바이트로 형식을 알아보더라도 받아들이지 않는다. 기존 `Png`, `Jpeg`는 지금 앱을 깨뜨리지 않도록 머리가 달라도 그리고 경고(`UNREADABLE_ASSET` 이유 문구)만 보낸다. 1.0 전에 엄격하게 바꿀지는 따로 정한다.
3. **형식 알아보기 도우미.** `AssetKind::sniff(&[u8]) -> Option<AssetKind>`는 PNG, JPEG, WebP, GIF, AVIF, SVG 머리를 알아보고 나머지는 `None`이다. URL에서 받은 바이트의 `Content-Type`은 자주 틀리므로 앱이 머리로 종류를 고를 수 있게 한다. 순수 Rust이고 의존성이 없다. 런타임 바이트는 이미 있는 `register_owned(kind, Vec<u8>)`로 등록한다.
4. **Renderer가 읽을 수 있는 형식을 Host가 미리 묻는 길은 두지 않는다.** 모든 대상이 세 형식을 다 읽으므로 물을 것이 없고, 손상된 파일은 등록 실패(`ProtocolError`)와 이유 문구로 온다.

**해독 위치.**

| 형식 | 데스크톱(macOS, Windows, Linux) | iOS | 웹 | Android(minSdk 26) |
|---|---|---|---|---|
| WebP, GIF 정지 | Skia(libwebp, wuffs) | Skia | Skia | `BitmapFactory` |
| 움직이는 GIF, WebP | skiko `Codec` | skiko `Codec` | skiko `Codec` | API 28 이상 `ImageDecoder` + `AnimatedImageDrawable`, 26-27은 첫 프레임과 경고 |
| AVIF, OS 해독기 | macOS 13 이상 ImageIO, Windows WIC(AV1 확장이 있을 때) | iOS 16 이상 ImageIO | 브라우저 `ImageDecoder` | API 31 이상 `ImageDecoder` |
| AVIF, 동봉 해독기 | libavif + dav1d(Linux 전부, AV1 확장이 없는 Windows, macOS 12 이하) | libavif + dav1d(iOS 15 이하) | 필요 없다(아래) | libavif의 Android 배포물(API 26-30) |

- **AVIF는 OS 해독기를 먼저 쓰고, 없거나 실패하면 동봉 해독기를 쓴다.** OS 해독기는 바이너리에 비용이 없고 하드웨어 해독을 쓸 수 있다. 동봉 해독기는 OS가 읽지 못하는 곳에서도 같은 그림을 보장한다.
- **동봉 해독기는 렌더러 자신의 네이티브 링크에 산다. Compose와 skiko 포크는 바꾸지 않는다.** Skia에 libavif를 켜는 길(skia-pack을 포크에서 빌드)은 Android에 닿지 않고(Android는 skiko를 쓰지 않는다) Skia 전체의 빌드를 포크가 떠안게 한다. 대신 Kotlin/Native 렌더러(macOS, Linux, Windows, iOS)는 고정한 버전의 libavif와 dav1d를 정적 라이브러리로 빌드해 `libcompose_rust_renderer.a`(Windows는 `dxc-windows-native.lib`)에 함께 넣고, 렌더러의 C 조각 `c/dxc_avif.c`를 함께 넣는다. 렌더러는 이 해독기를 이름으로 부르지 않는다. 렌더러는 해독기 자리(slot)를 정의하고, `dxc_avif.c`는 프로그램이 시작될 때 생성자(Windows는 `.CRT$XCU`)로 자기 함수를 그 자리에 넣는다. 아카이브의 멤버는 누가 이름을 불러야 링크되므로, 렌더러의 진입점이 앵커 심볼 `dxc_avif_anchor`를 불러 렌더러를 링크하는 모든 앱에 해독기가 들어가게 한다. Windows의 WIC 해독기(`dxc_wic_avif.c`)도 같은 방식으로 OS 해독기 자리에 들어간다. libavif와 dav1d의 소스는 태그와 tarball의 sha256으로 고정하고, 값이 다르면 빌드가 멈춘다. GraalVM native-image 렌더러(macOS, Linux, Windows)도 같은 해독기를 링크한다. 거기서는 `c/dxc_avif_graal.c`가 자리를 정의하고 `@CFunction`으로 부를 수 있는 함수로 감싼다. 창 코드가 아니므로 D19에 걸리지 않고, 경계 shim이 아니므로 FR-7에 걸리지 않는다. Android는 libavif 프로젝트가 내는 Android 배포물을 Maven 좌표로 받는다(PR-5와 같은 방식). 손으로 쓴 JNI는 없다.
- **JVM 개발 셸에는 AVIF 해독기가 없다.** C를 링크하지 않기 때문이다. 거기서 AVIF 자산은 빈 그림으로 그려지지 않고, 등록 실패(`ProtocolError`, 읽을 수 없는 자산)와 "JVM 개발 셸에는 해독기가 없고 네이티브 렌더러 빌드만 libavif와 dav1d를 싣는다"는 이유 문구로 온다. 개발 셸은 배포 대상이 아니므로 "모든 대상에서 읽는다"는 규칙의 예외가 아니다.
- **웹에는 동봉하지 않는다.** Kotlin/Wasm 렌더러가 도는 브라우저(WasmGC 필요: Chrome 119, Firefox 120, Safari 18.2 이상)는 Edge 119-120을 빼면 모두 AVIF를 읽고, 그 두 판은 이미 지원이 끝났다.
- **비용(배포된 아티팩트에서 잰 값, 2026-12-04).** dav1d 1.5: Homebrew arm64 공유 라이브러리 830,176바이트, Debian trixie amd64 `libdav1d7` 1.5.1 패키지 545.5kB(압축). libavif: Debian trixie amd64 `libavif16` 1.2.1 패키지 130.0kB(압축). 렌더러 하나는 대략 1MB 늘어날 것으로 본다. 정적 링크와 8비트 전용 dav1d 구성에서 실제로 늘어나는 크기와 Android 배포물의 ABI별 크기는 **아직 재지 않았고**, 구현 PR에서 대상마다 재어 여기에 적는다.
- **웹의 브라우저 해독은 비동기다.** 등록은 그 호출 안에서 끝나야 하므로(16.2) 등록은 바로 성공하고, 해독이 끝날 때까지 `Image`는 빈 자리로 그려진다. 해독에 실패하면 그때 `ProtocolError`를 낸다. 경계 호출에 JS가 끼는 것이 아니다. PR-6은 경계 호출에 대한 규칙이고 이것은 Renderer 안의 해독이다.

#### 16.8.1 움직이는 그림 (`Agreed`)

1. 프레임이 둘 이상인 GIF와 WebP는 기본으로 재생된다(브라우저와 같다). 반복 횟수는 파일이 정한 대로이고 없으면 한 번이다(GIF의 반복 확장이 없는 파일은 한 번 돈다). 프레임 길이는 파일의 값이고 10ms 미만은 100ms로 읽는다(브라우저들의 관례).
2. 재생 상태는 Renderer가 갖는다(D5, 16.6과 같은 규칙). 프레임마다 경계를 넘는 것은 없다.
3. 속성 `ImagePlayback`(태그 257, u32 enum `ImagePlayback`: `Auto=0`, `Paused=1`, `Once=2`, `Image`에만): `Auto`(기본, 재생), `Paused`(첫 프레임에 멈춤), `Once`(한 번 돌고 마지막 프레임에 멈춤). 모르는 값은 `ProtocolError`이고 `Auto`로 그린다.
4. 시스템의 "동작 줄이기"(macOS/iOS Reduce Motion, Windows 애니메이션 끄기, Linux 설정, Android 애니메이션 배율 0, 웹 `prefers-reduced-motion`)가 켜져 있으면 `Auto`와 `Once`도 첫 프레임에 멈춘다. FR-41의 동작 줄이기 규칙과 같다.
5. 끝났다는 것만 이벤트로 온다. 기존 `on_motion_finished`(속성 193 `OnMotionFinished`, 이벤트 페이로드 34 `MotionFinished`, 그림의 크기를 dp로 싣는다)를 그대로 쓰고, 새 이벤트 태그는 없다. 반복이 끝나 마지막 프레임에 멈출 때 한 번 온다. 무한 반복과 멈춘 그림은 보내지 않는다.
6. 화면 밖(보이는 영역이 빈 노드)에서는 프레임을 넘기지 않는다. 다시 보이면 멈춘 자리에서 이어서 돈다.
7. 프레임 해독은 UI 스레드에서 하지 않는다. 다음 프레임을 미리 해독하는 일은 Renderer의 작업 스레드가 하고, UI 스레드는 준비된 그림만 그린다(NFR-9). 메모리는 그림마다 프레임 두 장(지금 것과 다음 것)이고 전체 프레임을 쌓지 않는다.
8. Android 26-27에서는 `ImageDecoder`가 없으므로 첫 프레임만 그리고 경고(`UNREADABLE_ASSET` 이유 문구)를 보낸다. 폐기 예정인 `android.graphics.Movie`는 쓰지 않는다.
9. 그림을 풀다 실패해도 애플리케이션은 끝나지 않고, 마지막으로 푼 프레임이 남는다. [leader 승인] (darkpyonix leader, 2026-12-27)

**와이어.** `AssetKind 8 Webp, 9 Gif, 10 Avif`, 속성 257 `ImagePlayback`, enum `ImagePlayback`. 새 이벤트, 새 명령, 새 경계 진입점은 없다. 스키마 해시는 바뀐다.

```rust
static BANNER: &[u8] = include_bytes!("../assets/banner.webp");
static SPINNER: &[u8] = include_bytes!("../assets/loading.gif");
rsx! {
    Image { asset_id: asset(AssetKind::Webp, BANNER) }
    Image { asset_id: asset(AssetKind::Gif, SPINNER), playback: ImagePlayback::Once,
            on_motion_finished: move |_| done.set(true) }
}
```

수용 기준:
1. 손실 없는 WebP 한 장을 `AssetKind::Webp`로 등록해 `Image`로 그리면 기준 PNG와 픽셀이 같다. 데스크톱, iOS, 웹, Android에서 같다(fr16_8_webp_draws_like_the_png).
2. GIF 정지 그림이 같은 방식으로 그려진다(fr16_8_gif_draws_like_the_png).
3. 종류와 머리가 다른 바이트(`Webp`로 보낸 PNG)는 `UNREADABLE_ASSET`이고 id가 등록되지 않는다(fr16_8_kind_and_header_must_agree).
4. 프레임 셋, 각 100ms인 GIF가 `Auto`에서 시각 0, 100, 200ms에 각 프레임을 그리고(시험 시계 주입), `Once`는 마지막 프레임에 멈추며 끝남 이벤트가 한 번 온다(fr16_8_1_animated_gif_plays_by_frame_duration, fr16_8_1_once_stops_and_reports_finished).
5. `Paused`와 동작 줄이기는 첫 프레임에 멈춘다(fr16_8_1_paused_and_reduced_motion_hold_the_first_frame).
6. 움직이는 GIF가 있는 화면의 스틸 프레임에서 Host의 할당은 0이고 배치가 비어 있다(fr16_8_1_animation_crosses_no_boundary).
7. 화면 밖의 움직이는 그림은 프레임을 넘기지 않는다(fr16_8_1_offscreen_animation_does_not_advance).
8. 움직이는 WebP가 GIF와 같은 결과다(fr16_8_1_animated_webp_plays).
9. AVIF가 모든 대상에서 기준 PNG와 허용 오차 안에서 같다. OS 해독기가 있는 대상은 그것으로, 없는 대상(Linux, 해독기를 뺀 시험 구성)은 동봉 해독기로 그린다(fr16_8_avif_draws_on_every_target, fr16_8_avif_falls_back_to_the_bundled_decoder).
10. `AssetKind::sniff`가 PNG, JPEG, WebP, GIF, AVIF, SVG 머리를 알아보고 나머지는 `None`이다(fr16_8_sniff_recognises_headers).
11. `ImagePlayback`이 태그 257로 인코딩·디코딩되고, 보내지 않은 `Image`는 이전과 같은 배치를 쓴다(fr16_8_1_image_playback_round_trips).

손으로 확인하는 것:
- 움직이는 그림이 실제 창에서 매끄러운지(프레임 시간 측정은 자동, 체감은 손).
- Windows에서 AV1 확장이 있을 때(WIC)와 없을 때(동봉 해독기). CI 이미지에는 확장을 깔 수 없다.
- 큰 GIF(500프레임, 1080p)의 메모리와 프레임 시간을 재서 여기에 숫자를 적는다(NFR-3, NFR-9).

**역할 아이콘 단독 위젯과 A2UI 아이콘 역할** (이슈 #1166). 지금까지 `IconRole`은 `Button`, `Chip`, `MenuItem`, `NavigationItem`의 속성으로만 트리에 닿았고, 단독 `Icon`은 에셋 id만 받았습니다. 그래서 막대나 버튼이 아닌 자리에 아이콘 하나를 놓으려면 애플리케이션이 SVG를 직접 실어야 했습니다. Ember의 A2UI `Icon` 컴포넌트(FR-L43, DarkPyonix/darkpyonix-ember#1245)가 이름으로 고르는 59개 아이콘 중 `IconRole`에 없는 것이 이 이슈의 목록입니다.

1. **`RoleIcon(role: IconRole)`**: 역할 하나를 단독 아이콘으로 그리는 위젯 함수와 같은 이름의 호출 매크로입니다. 매개변수는 `Icon`·`IconAsset`과 같습니다(`modifier`, `color`, `content_scale`, `on_motion_finished`; `content_scale`은 아이콘이 무시합니다). 새 위젯 종류도 새 속성도 없습니다. `WidgetKind::Icon` 노드에 16.5의 `PropertyKind::Icon`(태그 60)으로 역할 태그를 싣고, `color`는 `Icon`과 같이 `Color`로 싣습니다. 경계는 그대로입니다.
2. Renderer는 `PropertyKind::Icon`이 있는 `Icon` 노드를 버튼과 탐색 항목이 역할을 그리는 것과 같은 경로(`RoleIcon`, `IconArtwork.kt`의 `iconGeometry`)로 그립니다. 크기·선 두께·끝 모양은 그 디자인 시스템의 `rules.icon(role)`이고, 색은 `color`가 있으면 그 색, 없으면 `Icon`과 같이 `OnSurface`입니다. 역할 색은 밝음과 어두움을 따릅니다.
3. **새 역할**은 `IconRole` 끝에 추가합니다. 기존 태그 1–40(`Delete=40`까지)은 그대로입니다: `AttachFile=41`, `CalendarToday=42`, `Call=43`, `Camera=44`, `Download=45`, `Edit=46`, `Event=47`, `Error=48`, `FastForward=49`, `FavoriteOff=50`, `Folder=51`, `Help=52`, `Info=53`, `LocationOn=54`, `LockOpen=55`, `Mail=56`, `NotificationsOff=57`, `Pause=58`, `Payment=59`, `Phone=60`, `Print=61`, `Rewind=62`, `SkipNext=63`, `SkipPrevious=64`, `StarHalf=65`, `StarOff=66`, `Stop=67`, `Upload=68`, `Visibility=69`, `VisibilityOff=70`, `VolumeDown=71`, `VolumeMute=72`, `VolumeOff=73`, `VolumeUp=74`, `Warning=75`, `MoreVert=76`, `AccountCircle=77`. 기존 `More`는 가로 점 세 개(A2UI `moreHoriz`)이고 `MoreVert`는 세로 점 세 개입니다. 기존 `Person`은 사람 윤곽이고 `AccountCircle`은 원 안의 사람입니다. `Call`은 수화기, `Phone`은 휴대 기기입니다. `VolumeMute`는 음파 없는 스피커, `VolumeOff`는 X가 붙은 스피커입니다. `CalendarToday`는 오늘 칸이 찍힌 달력, `Event`는 체크가 있는 달력입니다.
4. **그림의 출처**는 기존 역할과 같습니다. 데스크톱·웹·iOS 화면 안의 아이콘과 Android는 `IconArtwork.kt`의 `iconGeometry`(단위 상자 안의 선과 점, 데스크톱 원본과 Android 사본이 같은 파일)에 그린 그림이고, 디자인 시스템이 선 두께와 끝 모양으로 다르게 그립니다. `…Off`와 `VisibilityOff`는 해당 역할의 그림에 대각선을 더한 것입니다. iOS 시스템 탭 막대는 `IosNavigationShell.kt`의 SF Symbol 이름입니다: `paperclip`, `calendar`, `phone`, `camera`, `arrow.down.to.line`, `pencil`, `calendar.badge.clock`, `exclamationmark.circle`, `forward`, `heart.slash`, `folder`, `questionmark.circle`, `info.circle`, `mappin.and.ellipse`, `lock.open`, `envelope`, `bell.slash`, `pause`, `creditcard`, `iphone`, `printer`, `backward`, `forward.end`, `backward.end`, `star.leadinghalf.filled`, `star.slash`, `stop`, `arrow.up.to.line`, `eye`, `eye.slash`, `speaker.wave.1`, `speaker`, `speaker.slash`, `speaker.wave.3`, `exclamationmark.triangle`, `ellipsis.vertical`, `person.crop.circle`(태그 순서).

수용 기준:
1. `RoleIcon!(role, color = …)`은 `WidgetKind::Icon` 노드에 `Icon=Integer(태그)`와 `Color`를 싣고 `Asset`·`IconAsset`은 싣지 않으며, 함수 형식과 매크로 형식이 같은 배치를 냅니다(fr16_role_icon_sends_its_role_on_the_icon_property, fr39_call_macro_pictures_is_the_function_call).
2. 새 역할 37개가 태그 41–77로 인코딩·디코딩되고 아이콘 버튼에 닿으며, 기존 태그와 미지의 태그 동작이 변하지 않습니다(fr16_a2ui_icon_roles_have_stable_tags_and_reach_buttons).
3. Renderer가 역할을 단 `Icon`을 그 시스템의 아이콘 크기로, `color`의 색으로 그리고, 밝음과 어두움에서 각각 그 색이며 프로토콜 오류가 없습니다(fr16_role_icon_draws_its_role_at_icon_size_in_its_tint).
4. 새 역할마다 그림이 있고 일곱 디자인 시스템과 두 색 구성에서 크기와 선 두께가 있으며, 글자가 빈 아이콘 버튼이 빈 글리프로 남지 않고 역할 이름을 접근성 이름으로 갖습니다(fr16_sample_roles_have_artwork_in_every_system_and_scheme, fr16_sample_icon_buttons_draw_and_have_accessible_names).
5. 새 역할의 그림은 다른 모든 역할의 그림과 다릅니다. 특히 `MoreVert`≠`More`, `AccountCircle`≠`Person`입니다(fr16_a2ui_roles_have_their_own_artwork).
6. iOS 시스템 탭 막대는 새 역할마다 위 목록의 심볼을 쓰고, 새 역할의 심볼은 서로 다릅니다(fr16_a2ui_roles_have_their_own_ios_symbols).

### FR-17 커스텀 드로잉 (`Agreed`)

FR-15의 위젯 25개는 사각형, 모서리, 테두리, 그림자까지입니다. 기존 위젯을 아무리 조합해도 **새 픽셀은 나오지 않습니다.** 차트, 스파크라인, 서명 패드, 커스텀 로딩 표시, 아바타 링이 전부 여기 걸립니다.

Renderer가 AOT 컴파일된 바이너리이므로 Host가 그리기 코드를 보낼 수는 없습니다(D7). 대신 **닫힌 드로잉 명령 집합**을 보냅니다.

#### 17.1 Canvas 위젯

위젯 태그 `Canvas = 26`(FR-15.2에도 등재). 자식 노드 대신 드로잉 명령 목록을 갖습니다. 크기는 Modifier가 정하고, 좌표는 위젯 좌상단 기준 dp입니다.

#### 17.2 드로잉 명령

명령도 고정 레이아웃 레코드입니다(PR-4). 한 명령은 `(tag: u16, length: u16, paint: u64, a: f32, b: f32, c: f32, d: f32, e: f32, f: f32)`입니다.

| 태그 | 명령 | a-f |
|---|---|---|
| 1 | `Line` | x1, y1, x2, y2, stroke_width |
| 2 | `Rect` | x, y, w, h, stroke_width (0이면 채움) |
| 3 | `RoundRect` | x, y, w, h, radius, stroke_width |
| 4 | `Circle` | cx, cy, radius, stroke_width |
| 5 | `Arc` | cx, cy, radius, start_deg, sweep_deg, stroke_width |
| 6 | 예약(물러난 `PolylineRef`) | 쓰지 않습니다. 점 에셋 종류가 없어 그린 적이 없고, 같은 선은 `Path`(태그 8)가 그립니다. 받으면 `ProtocolError`입니다(17.7) |
| 7 | `TextAt` | 문자열 (offset, length), x, y, `TypeRole`, `alignment`(17.5) |
| 8 | `Path` | 17.4의 레코드. 낱말 대신 경로 데이터의 오프셋과 개수, `stroke_width`, `style` |

- `paint`는 FR-13.1의 `Paint`를 그대로 씁니다. 따라서 **`ColorRole`을 보낼 수 있고, 그러면 디자인 시스템이 색을 정합니다.** Canvas라고 해서 FR-14 바깥으로 나가지 않습니다.
- 점이 많은 경로는 레코드에 넣지 않고 목록의 데이터 영역에 두고 오프셋으로 가리킵니다(17.4). 그래서 명령 레코드가 고정 길이를 유지합니다. 에셋으로 등록하지 않는 것은 등록된 바이트가 프로세스가 끝날 때까지 남아, 매 틱 바뀌는 데이터가 메모리를 계속 키우기 때문입니다.
- 셰이더와 이미지 브러시는 넣지 않습니다. 13.7의 제외 사유가 그대로 적용됩니다. 그라데이션은 FR-23.1의 등록된 브러시(`Paint::Asset`)로 그리고, 직선, 2차, 3차 곡선의 경로는 17.4입니다(D28, 소유자 U1 결정 2026-12-04).
- 명령 목록이 바뀌지 않은 프레임은 명령을 다시 보내지 않습니다. 목록은 노드 속성이고, 변경 없으면 Mutation이 없습니다.

#### 17.2.1 명령 목록을 나르는 속성

- 속성 태그는 15.2.2의 26-29 블록에서 `Commands=50` 하나입니다. Canvas가 갖는 유일한 속성입니다.
- 명령 레코드는 36바이트 고정입니다(`tag`와 `length`가 각 2바이트, `paint`가 8바이트, `a`-`f`가 각 4바이트). `length`는 항상 36이고, 길이를 읽는 쪽이 모르는 태그를 건너뛸 수 있게 자리를 지킵니다.
- `a`-`f`는 32비트 낱말 6개입니다. 기하 값은 `f32`로, 에셋 id와 문자열 오프셋과 역할 태그는 `u32`로 읽습니다.
- 속성 값 종류에 `Bytes`를 더합니다. 레이아웃은 문자열과 같은 `(offset: u32, length: u32)`이고, 바이트도 같은 방식으로 레코드 영역 뒤에 놓입니다(PR-4 그대로). UTF-8 검사만 하지 않습니다.
- 값은 명령 배열 다음에 `Path`의 경로 데이터(17.4)와 `TextAt`의 문자열들이 이어붙은 덩어리 하나입니다. `TextAt`의 `(offset, length)`는 **그 덩어리의 시작 기준** 바이트 오프셋이라, 명령 목록은 배치 안에서 자기 자신만으로 해석됩니다.

#### 17.3 수용 기준

- 꺾은선 차트 하나를 Rust `rsx!`만으로 그립니다. Kotlin 변경이 없습니다.
- `ColorRole`로 그린 선이 세 디자인 시스템에서 각 시스템의 색으로 나옵니다.
- 명령 목록이 그대로인 프레임에서 Host 힙 할당이 0입니다(NFR-9).

#### 17.4 경로: `Path` (`Agreed`, 이슈 #308, U1 소유자 결정, [leader, 2026-12-04])

요청한 쪽: Ember. 모니터와 에이전트 화면의 차트는 매끈한 곡선, 선 아래 채운 면적, 축 이름표가 필요하고, VCS 화면의 커밋 그래프(darkpyonix-ember#249)는 가지를 잇는 곡선이 필요합니다. 지금 명령으로는 곡선을 `Line` 조각으로 쪼개야 하고, 채운 면적은 그릴 수 없습니다. `PolylineRef`는 점 에셋 종류가 없어 아무것도 그리지 않습니다. 그래서 VCS 화면은 그래프 없는 목록으로 나가 있습니다.

**레코드(태그 `Path = 8`, 36바이트, 17.2의 공통 머리 그대로)**

| 바이트 | 필드 | 뜻과 이유 |
|---|---|---|
| 0 | `tag: u16` = 8 | |
| 2 | `length: u16` = 36 | 17.2.1 그대로 |
| 4 | `paint: u64` | FR-13.1의 `Paint`. 역할, 리터럴, FR-23.1 브러시(`Asset`) 모두 됩니다. 새 색 표현은 없습니다 |
| 12 | `data_offset: u32` | 경로 데이터의 시작. **목록 시작 기준** 바이트 오프셋으로, `TextAt`의 문자열과 같은 규칙입니다 |
| 16 | `verb_count: u32` | 동사 수 |
| 20 | `point_count: u32` | 점 수. 동사가 쓰는 점의 합과 같아야 합니다 |
| 24 | `stroke_width: f32` | 0이면 채움, 양수면 그 dp 굵기로 선. `Rect`, `Circle`, `Arc`와 같은 규칙입니다 |
| 28 | `style: u32` | 바이트 0 `PathFillType`(`NonZero=1`, `EvenOdd=2`), 바이트 1 `StrokeCap`(`Butt=1`, `Round=2`, `Square=3`), 바이트 2 `StrokeJoin`(`Miter=1`, `Round=2`, `Bevel=3`), 바이트 3은 0. 0은 보내지 않음이고 Compose 기본값(`NonZero`, `Butt`, `Miter`)입니다 |
| 32 | 예약 `u32` | 0이어야 합니다 |

**경로 데이터(목록의 데이터 영역, 레코드 영역 뒤)**: 점 `point_count`개(`x: f32`, `y: f32`, 8바이트씩), 그 뒤에 동사 `verb_count`개(`u8`). 동사는 `MoveTo=1`(점 1), `LineTo=2`(점 1), `QuadraticTo=3`(점 2), `CubicTo=4`(점 3), `Close=5`(점 0)입니다. 이름은 Compose `Path`의 `moveTo`, `lineTo`, `quadraticTo`, `cubicTo`, `close`를 따릅니다(PR-7).

- **점은 목록 안에 있고 에셋이 아닙니다.** 목록은 노드 속성이므로 바뀌지 않은 프레임에는 Mutation이 없고 복사도 없습니다(17.2 마지막 줄). 바뀐 프레임의 비용은 바뀐 문자열과 같은 한 번의 복사입니다. 에셋으로 등록하면 데이터가 바뀔 때마다 새 id와 붙들린 바이트가 남아, 매 틱 바뀌는 차트가 메모리를 계속 키웁니다.
- **채움과 선을 같이 그리려면 레코드 둘이 같은 `data_offset`을 가리킵니다.** 데이터는 한 번만 실리고, 레코드는 고정 길이를 지킵니다. 그리는 순서는 레코드 순서입니다(보통 채움 다음 선).
- 채움은 닫히지 않은 하위 경로를 닫은 것으로 칠합니다(Skia, Compose와 같음).
- 좌표는 다른 명령과 같습니다. `view_box`(FR-63)가 있으면 점은 가로 `scaleX`, 세로 `scaleY`로 늘고 `stroke_width`는 dp 그대로입니다.
- 브러시(`Paint::Asset`)의 비율 좌표는 Canvas 크기 기준입니다. 다른 Canvas 명령과 같고, 면적 차트의 세로 그라데이션은 `Brush::vertical`로 됩니다.
- **레코드 영역의 끝**: 어떤 레코드라도 데이터 영역을 가리키면, 레코드 영역은 그런 오프셋 중 가장 작은 값에서 끝납니다. 그 안의 모르는 태그는 `length`만큼 건너뛰고 `ProtocolError`로 알립니다. 아무 레코드도 데이터를 가리키지 않는 목록은 지금 규칙 그대로입니다. 이유: 이진 점 데이터는 우연히 레코드 머리처럼 읽힐 수 있어서, "읽히지 않는 첫 자리" 규칙으로는 결과가 데이터 값에 따라 달라집니다.

#### 17.5 Canvas 글자: 기준점과 역할 글꼴 (`Agreed`, 이슈 #308, U1 소유자 결정, [leader, 2026-12-04])

`TextAt`(태그 7)을 그대로 쓰고 비어 있는 여섯 번째 낱말을 채웁니다. 새 태그는 없습니다.

| 낱말 | 필드 | 뜻 |
|---|---|---|
| 0, 1 | `text_offset`, `text_length` | 지금 그대로(목록 시작 기준 UTF-8) |
| 2, 3 | `x`, `y` | 기준점(dp, `view_box`면 비율로 늘어남) |
| 4 | `type_role` | `TypeRole`. 크기, 굵기, 줄 높이, **글꼴**을 테마가 정합니다 |
| 5 | `alignment: u32` (새) | 기존 `Alignment`(`TopStart=1` ... `BottomEnd=9`). (`x`, `y`)에 글자 상자의 어느 점이 놓이는지입니다. 0은 `TopStart`, 즉 지금 동작이라 기존 목록의 픽셀은 바뀌지 않습니다 |

- 축 이름표가 쓰는 모양: Y축은 `CenterEnd`(눈금 왼쪽에 오른쪽 맞춤, 세로 가운데), X축은 `TopCenter`.
- **Canvas 안의 `Start`와 `End`는 항상 왼쪽과 오른쪽입니다.** Canvas 좌표는 레이아웃 방향을 따라 뒤집히지 않으므로, 기준점만 뒤집히면 RTL에서 이름표가 축 반대편으로 갑니다.
- 글꼴은 역할이 정합니다. FR-23.2와 FR-52의 테마 역할 글꼴(`with_font`, `with_default_font`, 글꼴 스택의 글자 단위 대체)을 `Text`와 똑같이 씁니다. 명령마다 글꼴을 고르는 길은 두지 않습니다(23.2가 역할 있는 글자에 노드별 글꼴을 막는 것과 같은 이유).
- 한 줄로 그리고 줄을 바꾸지 않습니다. 이름표 자리를 미리 비우려면 PR-2.1의 측정 호출에 같은 역할을 주어 폭을 얻습니다. 같은 역할이므로 측정과 그림이 같은 값입니다.
- 색은 `paint`입니다(브러시도 됩니다).

#### 17.6 Renderer 동작과 할당

- 목록 바이트, 테마, 밀도, 글꼴 해석기가 같으면 준비된 목록을 다시 씁니다. 명령마다 Compose `Path`(동사를 `moveTo`/`lineTo`/`quadraticTo`/`cubicTo`/`close`로 한 번 재생), 해석된 `Brush`, `Fill` 또는 `Stroke(width, cap, join)`, `TextLayoutResult`(`TextMeasurer`로 한 번 측정)를 미리 만들어 둡니다. 그리는 단계는 `drawPath`와 `drawText(layoutResult, topLeft)`만 부르고 객체를 만들지 않습니다.
- `view_box`의 크기가 바뀌면 늘린 `Path`를 한 번 다시 만들어 캐시합니다. 크기가 그대로인 프레임에서는 다시 만들지 않습니다.
- 이 규칙은 기존 명령(`Line`, `Rect`, `TextAt` 등)에도 같이 적용됩니다. 지금의 프레임마다 `SolidColor`, `TextStyle`, `String` 생성은 없어집니다.

#### 17.7 오류 (NFR-7)

잘못된 명령은 그 명령만 그리지 않고, 목록의 나머지는 그립니다. 오류는 **목록을 처음 준비할 때 한 번** `ProtocolError`로 알립니다. 다시 그릴 때마다 알리지 않습니다. 경우:

1. 모르는 동사(0 또는 5 초과).
2. 동사가 쓰는 점의 합이 `point_count`와 다름(모자람과 남음 모두).
3. 첫 동사가 `MoveTo`가 아님. Compose는 (0, 0)에서 시작한다고 보고 받아 주지만, 그 결과는 의도가 아닐 가능성이 높고 SVG와도 다릅니다.
4. `data_offset + point_count*8 + verb_count`가 목록 밖이거나 넘침(`LengthOverflow`).
5. 유한하지 않은 좌표, 음수나 유한하지 않은 `stroke_width`.
6. `style`의 모르는 값, 0이 아닌 예약 낱말.
7. `TextAt`의 모르는 `alignment`. 그 글자는 `TopStart`로 그리고 알립니다(글자가 사라지는 것보다 낫습니다).
8. 레코드 영역 안의 모르는 태그(17.4의 끝 규칙).
9. 태그 6(물러난 `PolylineRef`). 그리지 않고 알립니다.

Rust 쪽 디코드는 `ProtocolError::InvalidDrawCommand` 하나로 묶고, Renderer는 `TableError`의 새 코드 하나(`INVALID_DRAW_COMMAND`)로 보냅니다. 메시지는 어느 명령의 몇 번째 동사인지 말합니다.

#### 17.8 Rust API

```rust
use compose_rust::drawing::{DrawList, Path, Stroke};
let line = Path::monotone_cubic_through(&points);           // 넘치지 않는 곡선(Host 계산, 와이어 없음)
let area = line.clone().line_to(w, h).line_to(0.0, h).close();
DrawList::builder()
    .fractional()
    .fill_path(&area, Paint::Asset(fade_brush))              // 채움
    .stroke_path(&line, Paint::Role(ColorRole::Primary), Stroke::new(1.5).round())
    .text(Paint::Role(ColorRole::OnSurfaceVariant), "100", 0.0, 0.0, TypeRole::Caption, Alignment::CenterEnd)
    .build();
```

- `Path`(Compose 이름, `compose_rust::drawing`에 두고 prelude에는 넣지 않음. `std::path::Path`와 겹치지 않게): `new`, `move_to`, `line_to`, `quadratic_to`, `cubic_to`, `close`, `fill_type(PathFillType)`, 그리고 `polyline(points)`와 `monotone_cubic_through(points)` 도우미.
- `DrawListBuilder::fill_path`, `stroke_path`, `path(&Path, fill: Option<Paint>, stroke: Option<(Paint, Stroke)>)`. `path`는 데이터를 한 번 쓰고 레코드 둘을 냅니다. 빌더는 경로 데이터를 레코드 바로 뒤, 문자열보다 앞에 놓습니다.
- `text(paint, text, x, y, role, alignment)`. 기존 `text_at`은 `alignment = TopStart`인 같은 함수로 남습니다.
- `Canvas!`와 `CanvasScope`는 바뀌지 않습니다. `DrawList`가 늘 뿐입니다.
- dioxus-compose: `canvas` 요소는 그대로 `DrawList`를 받습니다. 그쪽 일은 `Path`, `Stroke`, `PathFillType` 다시 내보내기와 `canvas_drawing.rs` 테스트 한 건입니다.

#### 17.9 수용 기준

1. 경로 명령이 고정 길이로 왕복하고, 디코드 결과와 경로 데이터가 입력과 같습니다(`fr17_path_round_trips_in_a_fixed_length_record`).
2. 새 체크인 벡터(경로 채움, 경로 선, `alignment` 있는 `TextAt`)를 Rust와 Kotlin이 같은 명령으로 읽습니다. 기존 Canvas 벡터의 바이트는 그대로입니다(`fr17_path_vector_decodes_the_same_on_both_sides`, 기존 `fr17_every_drawing_command_in_the_vector_round_trips` 유지).
3. `path(&p, Some(fill), Some(stroke))`는 데이터를 한 번 싣고 두 레코드가 같은 오프셋을 가리킵니다(`fr17_fill_and_stroke_share_one_path_data`).
4. 레코드 머리처럼 보이는 점 값을 담은 목록이 데이터 오프셋에서 정확히 끝납니다(`fr17_records_end_at_the_first_data_offset`).
5. (0,100)-(0,0)-(100,0)-(100,100) 3차 곡선의 선이 (50,25) 픽셀을 칠하고 (50,100)은 칠하지 않습니다. 곡선이지 직선이 아닙니다(`fr17_cubic_path_draws_a_curve`). 같은 곡선을 2차로 올린 경로가 픽셀이 같습니다(`fr17_quadratic_path_matches_its_cubic_elevation`).
6. 선 아래를 닫은 경로를 채우면 선 아래 픽셀은 채워지고 위는 비어 있습니다(`fr17_filled_area_under_a_line`). `EvenOdd` 두 고리의 안쪽은 비고 `NonZero`는 찹니다(`fr17_even_odd_leaves_the_inner_ring_empty`).
7. `Brush::vertical` 채움의 위와 아래 픽셀이 두 정지점 색입니다(`fr17_path_fill_takes_a_registered_brush`).
8. `fractional()` 경로가 80dp와 160dp Canvas에서 같은 비율로 늘고 선 굵기는 둘 다 같은 dp입니다(`fr17_path_points_scale_with_the_view_box_but_stroke_stays_dp`).
9. `CenterEnd` 글자의 잉크 오른쪽 끝이 `x`에서 1dp 안이고 세로 가운데가 `y`에서 1dp 안입니다(`fr17_text_alignment_center_end_sits_left_of_the_point`). `alignment = 0`인 기존 목록의 픽셀은 이전과 같습니다(`fr17_text_without_alignment_keeps_top_start`).
10. 테마가 글꼴 스택을 준 역할의 Canvas 한글이 번들한 한글 얼굴로 그려집니다(`fr17_canvas_text_uses_the_role_font`).
11. 17.7의 경우 1-9가 각각 `ProtocolError`를 한 번 내고, 같은 목록의 다른 명령은 그려지며, 다시 그려도 오류가 늘지 않습니다(`fr17_bad_path_is_reported_once_and_skipped`, Rust `fr17_bad_path_decodes_to_invalid_draw_command`).
12. **NFR-9**: 시리즈 셋(각 240점, `monotone_cubic_through`, 채움과 선)과 이름표 12개인 차트를 목록 변경 없이 120번 다시 그리는 동안 Renderer의 프레임당 힙 할당이 0바이트입니다(`BoundaryCostTest` 방식, `fr17_redrawn_chart_allocates_nothing_in_the_renderer`). 같은 프레임들에서 Host 할당도 0입니다(`fr17_unchanged_chart_list_allocates_nothing_on_the_host`). 데이터가 바뀌는 프레임에서 그 목록을 다시 만드는 Host 처리가 스트리밍 프레임 예산(1ms) 안입니다(벤치 `fr17_chart_list_rebuild`, 수치 기록).
13. 손 확인: Ember 모니터 차트와 VCS 그래프가 Rust만으로 그려지고 Kotlin 변경이 없습니다(17.3 첫 줄과 같은 기준). 데스크톱 렌더러 셋은 같은 인터프리터 파일이므로 2-11이 셋을 덮습니다.

### FR-18 포인터 제스처 (`Agreed`, 1.1 범위)

**2026-09-22: 1.0 범위 밖으로 정했습니다.** 설계는 아래에 다 적혀 있고 태그까지 배정되어 있으므로, 나중에 채워도 이미 나간 것은 움직이지 않습니다. 클릭과 키보드로 동작하는 UI는 지금도 만들 수 있고 샘플 열한 개가 그 증거이므로, 이것이 없는 것은 1.0이 깨져 있는 것이 아니라 1.0에 없는 기능입니다.

**이 요구사항은 코드에 하나도 들어와 있지 않습니다.** 아래 표의 여덟 이벤트 중 스키마에 있는 것은 없고, 렌더러에 제스처 인식기도 없습니다. 자리는 비워 두었습니다. `ValueChanged`가 태그 16을 쓰는 것이 그 흔적이고, 그래서 나중에 채워도 이미 배정된 태그는 움직이지 않습니다.

요구사항마다 이름을 딴 테스트를 세어 보다 드러났습니다. `fr18_`로 시작하는 테스트가 한 건도 없고, 다른 이름으로 존재하지도 않습니다. 문서가 코드보다 앞서 있던 것이고, 그렇게 보이지 않게 두는 것이 더 나쁩니다.

입력이 `Clicked`와 `KeyDown`뿐이었습니다. 제스처 인식은 Compose 쪽에서 일어나므로 위젯 조합으로 만들어낼 수 없고, 없으면 Host가 우회할 방법도 없습니다.

#### 18.1 이벤트

이벤트 태그 8부터 이어 붙입니다(1-7은 배정 완료). **8-15는 제스처가 예약합니다.** 값 변경 이벤트는 16번입니다(15.2.5).

**2026-09-21 정정**: 픽커 구현이 SPEC에 없는 `ValueChanged`를 태그 8에 넣어 이 예약을 침범한 채 develop에 들어갔습니다. 코드와 SPEC이 어긋나면 코드를 고친다는 규칙에 따라, 그 이벤트를 16번으로 옮기고 아래 15.2.5로 명세합니다.

| 태그 | 이벤트 | 페이로드 |
|---|---|---|
| 8 | `PointerEnter` | 없음 |
| 9 | `PointerExit` | 없음 |
| 10 | `LongPress` | x, y (f32) |
| 11 | `ContextMenu` | x, y (f32). 우클릭, 그리고 터치의 관례적 대응 동작 |
| 12 | `DragStart` | x, y (f32) |
| 13 | `DragMove` | x, y, dx, dy (f32) |
| 14 | `DragEnd` | x, y (f32) |
| 15 | `Scroll` | dx, dy (f32). 휠과 트랙패드 |

- 좌표는 이벤트를 받은 노드 기준 dp입니다. 화면 좌표를 보내지 않습니다. Host는 창 위치를 모르고, 알 필요도 없습니다.
- 구독하지 않은 제스처는 **인식기를 붙이지 않습니다.** `on_drag_move`를 선언한 노드에만 드래그 인식이 걸립니다. 모든 노드에 거는 것은 NFR-9 위반입니다.
- `DragMove`는 프레임당 최대 1건으로 합칩니다. 포인터 이벤트는 프레임보다 자주 오므로 합치지 않으면 프레임당 여러 번 VirtualDom을 돌게 됩니다.
- FR-12의 `consume`이 그대로 적용됩니다. 부모로 전파할지는 핸들러가 정합니다.
- HTML 경로의 노드 단위 포인터 입력(호버, 누름, 휠, 끌기, 캡처)은 FR-46이 `Pointer` 이벤트 하나로 다룹니다. 8번은 `Pointer`가 되고 9번은 쓰지 않는 예약입니다. 아래 표의 `PointerEnter`, `PointerExit`, `ContextMenu`, `Scroll` 행은 구독한 노드에 대해서는 FR-46이 대체합니다.
- 플랫폼 차이는 Renderer가 흡수합니다. 터치에는 호버가 없으므로 iOS와 Android에서 `PointerEnter`는 발생하지 않습니다. Host 코드는 그대로 두고, 호버로만 보이는 UI를 두지 않는 것은 애플리케이션의 책임입니다.

#### 18.1.1 핸들러 속성 태그

제스처는 어느 위젯에나 붙으므로 15.2.2의 위젯별 블록에 들어가지 않습니다. 그 블록들 뒤에 이어 붙입니다.

`OnPointerEnter=67, OnPointerExit=68, OnLongPress=69, OnContextMenu=70, OnDragStart=71, OnDragMove=72, OnDragEnd=73, OnScroll=74`

**처음에는 60번부터였습니다.** 그 사이에 60에서 66이 실제로 쓰였습니다. `Icon=60`, `Slot=61`, `Columns=62`, `MinColumnWidth=63`, `Spans=64`, `OnFilesEntered=65`, `OnFilesDropped=66`이고, 모두 구현되어 프로토콜에 들어가 있습니다. 예약은 구현된 태그를 비켜야 하므로 블록 전체가 그 뒤인 67번으로 옮겨집니다. 제스처는 아직 구현되지 않았으므로 이 이동으로 움직이는 바이트는 없습니다. 태그는 추가 전용이고, 그 규칙이 지켜야 하는 것은 이미 전송된 값이지 아직 전송된 적 없는 예약이 아닙니다.

값은 기존 핸들러 속성과 같은 핸들러 id이고, 값이 없으면(`None`) 구독이 사라집니다. Renderer는 핸들러 id가 있는 축에만 인식기를 붙입니다.

#### 18.2 수용 기준

- 호버로 버튼을 띄우는 코드가 macOS에서 동작하고, iOS에서 이벤트가 오지 않아도 앱이 깨지지 않습니다.
- 드래그로 항목을 옮기는 목록에서 `DragMove`가 프레임당 1건입니다.
- 제스처를 선언하지 않은 노드에는 인식기가 붙지 않습니다(인터프리터 단위 테스트).

### FR-19 창 크롬 (`Agreed`)

데스크톱 창이 지금 플랫폼 기본 타이틀바를 그대로 씁니다. macOS는 오래전에 타이틀바가 앱 내용 안으로 들어가는 형태로 바뀌었고, GNOME은 클라이언트 사이드 데코레이션(CSD)이 기본이며, Windows 11도 캡션을 앱이 그리는 쪽이 일반적입니다. 지금 모습은 어느 플랫폼에서도 최신이 아닙니다.

**기본값을 현대적 크롬으로 바꿉니다.** 앱이 아무것도 요청하지 않아도 그렇게 보여야 합니다. 네이티브 데스크톱 UI를 표방하면서 10년 전 창을 띄우는 것은 FR-14.3에서 기본 테마를 adaptive로 바꾼 것과 같은 이유로 맞지 않습니다.

#### 19.1 플랫폼별 방식

세 플랫폼이 서로 다른 방식을 요구합니다. 공통 추상화를 억지로 만들지 않고, 플랫폼이 제공하는 것을 그대로 씁니다.

| 플랫폼 | 방식 | 창 버튼 |
|---|---|---|
| macOS | 타이틀바를 투명하게 하고 콘텐츠를 그 아래까지 확장 | **시스템이 그립니다** (신호등 버튼 유지) |
| Windows | 프레임은 유지하고 캡션 띠만 클라이언트 영역으로 되찾음 | 우리가 그립니다 |
| Linux | 장식 없는 창 + 앱이 캡션을 그림 (CSD) | 우리가 그립니다 |

**Windows에서 장식 없는 창을 쓰지 않습니다.** Windows의 프레임은 타이틀바만이 아닙니다. 드롭 섀도, 크기 조절 테두리, Snap Layouts, 복원 애니메이션이 전부 같은 프레임에서 나오고, 창 안에서 그릴 수 있는 것은 그중 하나도 없습니다. 처음 Windows에서 실행한 사람이 "테두리가 조잡하다"고 말한 것이 이것입니다.

**VS Code와 Windows Terminal이 하는 방식을 씁니다.** 프레임은 그대로 두고 캡션 띠만 가져옵니다. 창은 `WM_NCCALCSIZE`에서 자기 클라이언트 영역을 보고하는데, 기본 처리기가 프레임을 계산하게 둔 다음 위쪽 모서리만 원래 자리로 되돌리면, 좌우와 아래는 시스템의 것으로 남고 캡션이 있던 띠만 우리가 그릴 영역이 됩니다. 스타일을 건드리지 않으므로 섀도와 테두리와 Snap도 건드리지 않습니다.

두 가지가 딸려옵니다. **최대화된 창**은 테두리 두께만큼 모니터보다 크게 배치되므로 위쪽 모서리를 그대로 되돌리면 캡션이 화면 밖으로 나가고, 그만큼 안으로 들여야 합니다. **위쪽 크기 조절 띠**는 사라진 비클라이언트 영역에 있었으므로 `WM_NCHITTEST`가 대신 답하지 않으면 위에서만 크기를 못 바꾸는 창이 됩니다.

캡션 띠의 기하는 Kotlin과 네이티브 양쪽에 있습니다. Kotlin이 그리고 네이티브가 히트 테스트를 답하며, 둘이 어긋나면 캡션처럼 보이는데 끌리지 않는 줄이나 눌리지 않는 버튼이 생깁니다. 어느 쪽도 크래시가 아니고 CI에 나타나지 않으므로 `scripts/tests/windows-caption-metrics.test.sh`가 두 숫자를 맞춥니다.

**macOS에서 신호등 버튼을 직접 그리지 않습니다.** 위치, 모양, 호버 동작, 전체화면 전환, 접근성 레이블이 전부 시스템 소유입니다. 흉내 내면 반드시 어긋나고, 그건 네이티브를 표방하는 프로젝트에서 가장 눈에 띄는 실패입니다. AWT가 제공하는 클라이언트 속성(`apple.awt.fullWindowContent`, `apple.awt.transparentTitleBar`, `apple.awt.windowTitleVisible`)으로 충분하며 JNI가 필요 없습니다.

**macOS 창의 제목은 막대가 그립니다** ([leader 승인] (darkpyonix leader, 2026-12-28, #1412)). macOS의 기본 창과 `FullSize` 창은 시스템 제목을 그리지 않고, `TopAppBar`의 제목은 막대가 그립니다. `Chrome::System` 창만 시스템이 제목을 그립니다. 그리지 않는 창도 제목은 가집니다. Mission Control과 창 목록이 그 제목을 보여 주기 때문입니다(30.2).

#### 19.2 콘텐츠 안전 영역

콘텐츠가 타이틀바 아래까지 확장되면 **그 영역과 겹치는 문제**가 생깁니다. macOS 신호등 버튼 자리에 앱의 버튼을 그리면 둘 다 못 쓰게 됩니다.

- Renderer가 `WindowInsets` 값을 알고 있으며, 루트 노드에 적용합니다. Host는 이 값을 모릅니다.
- `TopAppBar`(FR-15.2 태그 23)를 루트 자식으로 두면, Renderer가 그것을 캡션 영역으로 인식해 시스템 버튼을 피해 배치하고 드래그 영역으로 만듭니다. `TopAppBar`가 없으면 콘텐츠 전체에 인셋을 적용합니다.
- **바가 캡션을 받으면 그 표면이 캡션 띠를 덮습니다.** 인셋을 바 위쪽에 두면 창 맨 위에 페이지 색 띠가 남고, 그것은 "콘텐츠가 타이틀바 아래로 확장된 창"이 아니라 "아무도 요청하지 않은 타이틀바가 있는 창"으로 읽힙니다. macOS 26이 타이틀바 영역과 툴바를 하나의 유리로 그리는 것과 같은 이유입니다(FR-14.1-4). 그래서 바는 창 맨 위에서 시작하고 최소한 캡션 띠만큼 높습니다.
- **바의 내용은 창 버튼과 같은 줄에 놓입니다.** 버튼 아래로 내려 두 줄을 만들지 않습니다. macOS 26은 툴바를 신호등 버튼과 같은 선에 두고, 아래로 미는 배치는 같은 내용을 담은 바를 두 배 높게 만들 뿐입니다. 버튼이 차지하는 폭만 앞쪽 패딩이 됩니다.
- 바를 찾을 때는 트리의 앞쪽 가장자리만 따라갑니다. `Column`과 `Box`처럼 화면에 보이지 않는 래퍼는 통과하고(앱은 `Column { TopAppBar { } ... }`라고 씁니다), 그 밖의 경로로 닿는 바는 창의 맨 위가 아니므로 캡션을 받지 않습니다.
- **드래그 영역**: 캡션 영역의 빈 공간을 잡고 창을 움직일 수 있어야 합니다. 상호작용 위젯(Button, TextField 등) 위에서는 드래그가 일어나지 않습니다.
- **캡션 띠의 색은 루트가 칠한 색입니다.** 창 전체를 테마의 배경색으로 칠하고 그 안에서 인셋을 주면, 자기 팔레트를 가진 앱은 본문과 맨 위 띠의 색이 어긋납니다. 페이지가 회색인데 띠만 흰색으로 남는 식입니다. 루트 노드가 `Background`를 직접 지정했다면 창의 바탕도 그 색이고, 지정하지 않았을 때만 테마의 배경색입니다. `Container`에서 "애플리케이션이 칠한 색이 이긴다"로 정한 것과 같은 규칙이며(FR-14), 이 규칙이 적용되는 범위가 노드에서 창까지 넓어지는 것뿐입니다.
- **전면 시각 요소도 캡션을 받습니다.** 트리의 앞쪽 가장자리가 `Image`이면 바와 같은 자격으로 캡션 띠를 가져갑니다. 받는 것은 바와 그림뿐입니다. 자기 배경을 칠했다는 이유만으로 주면, 페이지 전체를 담은 `Navigation` 같은 껍데기가 캡션을 가져가고 그 첫 줄의 글자가 창 버튼 아래로 들어갑니다. 껍데기의 색이 해야 할 일은 창을 채우는 것이고, 그건 바로 위 항목이 답합니다. 창 맨 위를 사진이나 색면이 채우는 화면에서 그 위에 인셋만큼의 빈 띠를 남기면, 바가 캡션을 받지 못했을 때와 똑같이 "아무도 요청하지 않은 타이틀바"로 읽힙니다. 창 버튼은 그 위에 그대로 그려지므로 가려지지 않습니다.
- ** 화면 키보드가 열려도 창은 밀려 올라가지 않습니다.** 페이지는 키보드의 위쪽 가장자리에서 끝나고, 위쪽 바와 위쪽 인셋은 움직이지 않습니다. 키보드 아래에 제스처 바 자리를 따로 남기지 않습니다. 창 전체를 밀어 올리면 바와 제목이 상태 표시줄 밑으로 들어가고, 키보드가 가린 아래쪽 줄은 여전히 보이지 않기 때문입니다. `Sheet`나 `Dialog`의 스크림은 계속 창 전체를 덮고, 키보드 위로 올라가는 것은 그 표면뿐입니다. Android에서는 Activity가 `adjustResize`로 키보드에 맞춰 크기를 바꾸고, iOS에서는 Compose가 포커스된 필드를 위해 화면을 미는 동작을 끕니다. 그대로 두면 Renderer가 이미 줄인 페이지가 한 번 더 움직입니다.
  - 수용 기준: `fr19_the_android_activity_resizes_for_the_keyboard`, `fr19_an_existing_pan_becomes_a_resize_and_keeps_its_state`, `fr19_the_build_applies_the_keyboard_resize_to_the_manifest` (생성되는 Android 매니페스트가 `adjustResize`를 쓰고, 이미 있던 `adjustPan`은 상태 플래그를 지킨 채 `adjustResize`로 바뀌며, 빌드가 그것을 매니페스트에 적용합니다).
  - 수용 기준: `fr19_the_page_ends_above_the_keyboard`, `fr19_the_keyboard_leaves_the_top_of_the_page_alone`, `fr19_a_navigation_along_the_bottom_still_stops_above_the_keyboard`, `fr19_with_no_keyboard_nothing_changes`, `fr19_the_page_shrinks_by_the_keyboard_and_the_bar_keeps_its_place`, `fr19_a_sheet_rises_above_the_keyboard_and_its_scrim_still_covers_the_window`, `fr19_a_dialog_is_centred_above_the_keyboard` (`KeyboardInsetTest`).
  - 수용 기준(수동 검사): Android 휴대폰에서 chat, notepad, todo의 텍스트 필드를 눌러 키보드를 연 화면을 캡처해, 위쪽 바가 제자리에 있고 페이지가 키보드 위에서 끝나며 시트의 스크림이 창 전체를 덮는지 **손으로 확인합니다.** 실제 기기의 IME 창 동작은 JVM 테스트가 재현하지 못합니다.
    - 확인(2026-11-20, Galaxy Z Flip 4 SM-F721N, develop의 샘플 APK, 삼성 키보드): chat과 notepad는 위쪽 바가 그대로이고 입력 줄과 상태 줄이 키보드 바로 위에서 끝납니다. todo의 작업 추가 시트에서 필드를 누르면 시트가 키보드 위로 올라가고 스크림이 상태 표시줄까지 창 전체를 덮습니다. 캡처는 `.scratch/pr-captures/android-2026-11-20/`에 있습니다.

#### 19.10 섬 페이지의 위쪽 여백 (`Agreed`)

루트의 콘텐츠가 섬(`AbsoluteBox`, HTML 페이지)인 페이지는 브라우저의 콘텐츠 영역처럼 띄웁니다. 기본 크롬에서는 일반 타이틀바 높이만큼, `Chrome::FullSize`에서는 0만큼 내려서 시작합니다. 위쪽 바나 그림은 지금처럼 캡션을 받습니다. 기본 창의 캡션은 통합 툴바 높이(macOS 26에서 52 이상)라서, 그만큼 내리면 같은 HTML을 Chromium으로 연 창(콘텐츠가 28에서 시작)보다 페이지가 한참 아래에서 시작하고 그 사이에 빈 띠가 남습니다(#1223). 리더의 결정입니다(darkpyonix leader, 2026-12-12, 소유자 위임).

수용 기준:

1. 기본 크롬(`Chrome::Modern`, `TitleBar::Normal`)에서 루트 콘텐츠가 섬인 페이지의 위쪽 가장자리가 일반 타이틀바 높이에 있고, 캡션 높이에 있지 않습니다. `fr19_10_an_island_page_is_inset_by_the_plain_title_bar`.
2. `Chrome::FullSize`에서 섬 페이지는 y=0에서 시작합니다. `fr19_10_an_island_page_under_full_size_starts_at_the_top`.
3. 위쪽 바나 그림으로 여는 페이지는 지금과 같이 캡션을 받습니다. `fr19_10_a_bar_or_an_image_still_takes_the_caption`.

#### 19.3 Host가 정할 수 있는 것

창 자체는 Renderer 소유이지만, 몇 가지는 애플리케이션이 정해야 합니다.

```rust
LaunchBuilder::new()
    .with_window(Window::new().title("Chat").size(900.0, 640.0))
    .launch(app);
```

- `title`, `icon`, `size`, `min_size`, `resizable`
- **`icon`은 FR-16의 에셋 id입니다.** 파일 경로도 이름도 아닙니다. 애플리케이션이 PNG를
  등록하고 그 id를 실으면, Renderer가 디코드된 것을 창에 붙입니다. 0은 "말하지 않음"이고,
  그러면 툴킷의 기본 아이콘이 나옵니다. 2026-09-23까지 그 기본값이 그대로 나오고 있었고,
  Windows 작업 관리자는 프로세스 아래에 창을 한 줄씩 보여 주므로 샘플이 전부 자바 커피잔을
  달고 있었습니다.
- **아이콘은 그 애플리케이션이 여는 모든 창에 붙습니다.** 렌더러가 세우는 첫 창만이 아닙니다. 부모 안에 다 들어가지 않는 팝업이나 대화 상자는 자기 플랫폼 창이 되고, 그 창은 첫 창을 세운 코드를 지나가지 않습니다. 또 아이콘은 에셋이라 첫 창이 이미 뜬 뒤에 도착하므로, 그 사이에 열린 창은 아무것도 없이 태어납니다. 그래서 그림은 창이 아니라 렌더러가 들고 있다가 그림이 바뀔 때 이미 열린 창 전부에 적용하고, 그 뒤에 열리는 창에도 적용합니다. 2026-09-24까지 서브 창이 자바 컵을 달고 있었던 것이 이것입니다.
- **샘플 열 개가 전부 아이콘을 지정합니다.** 2026-09-24까지 `minimal` 하나만 지정했고, 나머지는 메인 창부터 자바 컵이었습니다. 그림은 `scripts/make-sample-icons.py`가 그리며, 색은 참조 문서가 각 샘플에 대해 적어 둔 것(강조색, 페이지 색)에서 옵니다(INTENT D14). `frames`는 창을 여는 경로가 없는 라이브러리 샘플이라 해당하지 않습니다.
- 아이콘을 창 설정에 두는 이유는 그것이 창의 성질이기 때문입니다. 노드가 아니므로 위젯
  속성일 수 없고, 디자인 시스템이 정할 것도 아닙니다. 어떤 애플리케이션인지는 애플리케이션만
  압니다.
- `chrome`: `Chrome::Modern`(기본) 또는 `Chrome::System`(플랫폼 기본 타이틀바)
- `Chrome::System`은 없애지 않습니다. 시스템 타이틀바가 필요한 도구형 앱이 있고, 무엇보다 **Modern이 깨졌을 때 돌아갈 곳**이 있어야 합니다.
- 창 버튼의 색, 위치, 모양을 Host가 지정하는 경로는 두지 않습니다. 버튼의 종류, 크기, 순서, 붙는 끝은 실제 운영체제의 몫이고, 디자인 시스템이 정하는 것은 그 버튼을 칠하는 색뿐입니다(19.5, [leader, provisional] (darkpyonix leader, 2026-11-16; owner rule)).

**어떻게 건너가는가: 경계 함수는 바뀌지 않습니다.** `compose_rust_renderer_run`에 인자를 붙이는 길은 PR-2에 걸리고, C 심과 iOS의 `@CName`과 스모크 하네스와 Rust 선언을 모두 따라가야 합니다. 그럴 필요가 없습니다.

- **창 설정은 `SetTheme`과 같은 모양의 레코드입니다.** 노드에 대한 것이 아니라 창 전체에 대한 것이고, rebuild마다 한 번 쓰이며 프레임마다 쓰이지 않습니다. 테마가 이미 그 자리를 쓰고 있으므로 새로운 개념이 아닙니다.
- **렌더러는 창을 만들기 전에 그것을 읽습니다.** `compose_rust_host_init`이 초기 배치를 돌려주므로, Renderer는 `Window`를 세우기 전에 init을 부르고 그 배치에서 창 설정을 꺼낸 다음, 그 값으로 창을 만듭니다. 배치는 창이 생긴 뒤 콘텐츠가 조립될 때 그대로 적용됩니다. init은 UI 스레드에서 도는 동기 호출이므로(PR-1) 창을 만드는 스레드와 같은 스레드입니다.
- **그래서 경계 표면은 그대로입니다.** 진입점이 늘지 않고 시그니처도 바뀌지 않으므로 PR-2의 변경이 아니라 FR-7의 스키마 변경입니다. 스키마 해시는 움직이고, 그것이 양쪽이 어긋나면 빌드 타임에 잡히는 이유입니다.
- **창이 이미 있는 플랫폼은 이 레코드를 무시합니다.** iOS와 Android와 브라우저에서 창은 우리 것이 아닙니다. 읽을 값이 없는 것이 아니라 적용할 곳이 없는 것이므로, 무시가 오류보다 옳습니다.

#### 19.4 수용 기준

1. 아무 설정 없이 실행한 창이 macOS에서 신호등 버튼을 유지하면서 콘텐츠가 타이틀바 영역까지 올라옵니다. 타이틀 문자열은 표시되지 않습니다.
2. Windows와 Linux에서 시스템 타이틀바가 없고, 최소화·최대화·닫기가 동작하며, 캡션 빈 영역 드래그로 창이 움직이고, 가장자리로 크기 조절이 됩니다.
3. `TopAppBar`가 있는 앱에서 그 내용이 macOS 신호등 버튼과 겹치지 않습니다.
4. `TopAppBar`가 없는 앱의 콘텐츠가 캡션 영역에 가려지지 않습니다.
5. `Chrome::System`으로 실행하면 플랫폼 기본 타이틀바가 그대로 나옵니다.
7. 루트가 자기 배경색을 지정한 창에서 캡션 띠가 그 색이고, 지정하지 않은 창에서 테마의 배경색입니다.
8. 트리가 `Image`로 열리는 창에서 그 그림이 창 맨 위부터 그려지고, 창 버튼이 그 위에 남습니다.
6. 창 버튼이 접근성 트리에 노출됩니다. macOS는 시스템이 제공하므로 자동이고, Windows와 Linux는 우리가 그리므로 역할과 레이블을 직접 붙여야 합니다.

#### 19.7 타이틀바 모드 (`Agreed`)

19.3의 `Chrome`은 **누가 캡션을 그리는가**를 고릅니다. 이것은 그 안에서 **그 캡션이 어떤 창의 것인가**를 고릅니다. 두 값이고 `Window`에 실립니다.

```rust
Window::new().with_title_bar(TitleBar::Normal)
```

- `TitleBar::Normal`이 **기본값**입니다. 지금 그 플랫폼의 애플리케이션이 실제로 그러한 창입니다.
- `TitleBar::Simple`은 보통 창입니다. 도구형 애플리케이션과, `Normal`이 어색해지는 자리를 위한 것이며, `Chrome::System`이 `Chrome::Modern`에 대해 그러하듯 **돌아갈 곳**입니다.

**플랫폼마다 무엇이 달라지는지는 다릅니다.** 모드는 두 개의 답 중 하나를 고르는 것이고, 그 답이 무엇인지는 디자인 시스템이 정합니다(FR-14.1). macOS의 반경과 버튼 자리는 예외로, 시스템에서 읽습니다(아래). Host는 어느 쪽인지만 말하고 숫자를 말하지 않습니다.

| 플랫폼 | `Normal` | `Simple` |
|---|---|---|
| macOS | 창 버튼이 모서리에서 **더 들어와** 앉고, 창의 **모서리 반경이 더 큽니다**. macOS 26의 애플리케이션이 그러합니다 | 버튼이 보통 창의 자리에, 보통 창의 반경으로 |
| Windows | 캡션의 **높이**가 다릅니다. 버튼은 플랫폼이 두는 자리에 그대로 | 플랫폼 기본 높이 |
| Linux | 같은 규칙. 캡션의 높이만 다릅니다 | 플랫폼 기본 높이 |

- **버튼이 움직이는 것은 macOS뿐입니다.** Windows와 Linux의 캡션 버튼은 그 플랫폼의 오른쪽 끝에 붙는 것이 관습이고, 그것을 안쪽으로 들이는 애플리케이션은 없습니다. 창의 모서리 반경도 그 두 플랫폼에서는 창 관리자와 컴포지터의 것이지 애플리케이션의 것이 아닙니다. 그래서 두 곳에서 모드가 고르는 것은 높이 하나입니다.
- **`Chrome::System`에서는 아무 효과가 없습니다.** 플랫폼이 그리는 타이틀바의 높이도 버튼의 자리도 우리 것이 아닙니다. 값은 무시되고 오류가 아닙니다.
- **창이 없는 플랫폼도 무시합니다.** iOS와 Android와 브라우저에는 적용할 창이 없습니다. 19.3의 창 설정 전체가 이미 그렇습니다.
- **와이어**: `SetWindow` 레코드에 `title_bar`(u16) 한 칸과, 레코드를 4의 배수로 유지하는 패딩 한 칸이 붙습니다(28바이트에서 32바이트). 추가 전용이고 스키마 해시가 움직입니다.

수용 기준:

1. macOS에서 `Normal`로 연 창의 창 버튼 중심이 모서리에서 `Simple`로 연 창보다 더 안쪽에 있고, 두 창의 모서리 반경이 다릅니다.
2. Windows와 Linux에서 두 모드의 캡션 높이가 다르고, 두 모드 모두 버튼은 그 플랫폼이 두는 끝에 있습니다.
3. `Chrome::System`으로 연 창은 두 모드에서 같습니다.
4. 아무것도 말하지 않은 애플리케이션은 `Normal`을 얻습니다.

**macOS의 반경은 표에서, 버튼 자리는 시스템에서 얻습니다.** 디자인 시스템의 상수(`ComponentRules`의 창 모서리 반경, 창 버튼 인셋)로 두지 않습니다. macOS는 툴바가 없는 보통 타이틀바와 툴바가 있는(통합) 타이틀바에 서로 다른 모서리 반경과 버튼 자리를 주고, 그 값은 OS 버전마다 바뀝니다. 상수 하나는 한 버전의 한 스타일만 맞습니다. 그런데 시스템은 창의 모서리 반경을 공개 API로 알려 주지 않습니다. 비공개 키(`_cornerRadius` 같은 것)로 읽으면 Mac App Store 심사가 거절하고, OS가 바뀌면 예고 없이 깨집니다. 그래서 반경은 타이틀바 스타일(단순, 툴바)과 macOS 주 버전을 키로 하는 표에서 얻습니다(macOS 26: 단순 16.75, 툴바 26.75). 표에 없는 새 버전은 알려진 마지막 행을 씁니다. 표의 행 가운데 macOS 14, 15, 26은 CI 러너에서 실제 화면의 모서리로 측정한 값입니다. macOS 11부터 13까지는 측정하지 않았습니다. 그 버전을 주는 러너가 없어서 14와 15의 값을 그대로 씁니다. 새 macOS가 값을 바꾸면 CI가 실제 화면에 그려진 모서리와 표를 비교해 잡습니다. 버튼 인셋은 공개 API(`standardWindowButton`의 프레임)로 그 창에서 읽습니다. macOS에서 `Simple`은 툴바 없는 타이틀바 스타일로, `Normal`은 툴바(통합) 타이틀바 스타일로 창을 엽니다. 이 선택과 표는 GraalVM 경로(`appkit_window.m`)와 Kotlin/Native 경로(`MacosWindow.kt`)가 함께 쓰는 공통 macOS 크롬 규칙(`MacosWindowChrome`)에 있습니다. 소유자의 결정입니다(2026-10-05, 표로 바꾸기는 같은 날 추가 결정).

5. macOS 창의 모서리 반경은 시스템이 그리는 모서리와 같고, 타이틀바 스타일(단순, 툴바)과 macOS 버전을 키로 하는 표에서 얻습니다(macOS 26: 16.75, 26.75). 창 코드 어디에도 비공개 API(`_cornerRadius` 같은 비공개 셀렉터나 KVC 키)가 없습니다. Mac App Store 심사가 그것을 거절하고 OS 업데이트가 그것을 깨기 때문입니다. CI가 표의 값을 실제 화면의 창 모서리와 비교하고, 새 macOS가 값을 바꾸면 실패합니다. 창 버튼 인셋은 그 창의 공개 API가 보고한 값입니다. `ComponentRules`에 창 모서리 반경과 창 버튼 인셋 값이 없습니다.
6. 공통 macOS 크롬 규칙으로 툴바 없는 보통 타이틀바(`Simple`, 작은 시스템 반경)와 툴바(통합) 타이틀바(`Normal`, 큰 시스템 반경)를 모두 고를 수 있습니다.
7. 콘텐츠의 위쪽 시작점과 캡션 인셋이 고른 스타일을 따릅니다. 두 스타일에서 바의 내용은 각자의 창 버튼과 같은 줄에 놓입니다(19.2).
8. 스타일마다 GraalVM 경로와 Kotlin/Native 경로가 같은 기하(모서리 반경, 버튼 자리, 콘텐츠 위쪽, 캡션 인셋)를 냅니다. 두 스타일 각각에 대해 테스트(JVM 단위 테스트, 실제 `NSWindow`를 여는 테스트, 셸 검사)가 이것을 확인합니다.

#### 19.9 창 맨 위까지 쓰기 (`Agreed`)

애플리케이션이 자기 상단 바를 직접 그리는데 그 바가 `TopAppBar`가 아니면(사이드바와 본문이 각자 맨 위를 쓰는 화면), 19.2의 규칙은 캡션 띠만큼의 빈 띠를 남깁니다. 그 띠가 콘텐츠를 아래로 밉니다. Ember가 그 경우입니다. 제안할 때의 번호는 FR-19.8이었지만 19.8이 이미 있어 19.9로 둡니다. 소유자의 결정입니다(2026-10-26, 질문과 답은 21.3.1과 같고, 기록 #344, #345). 이름과 기본 드래그 영역은 같은 날 리더의 결정입니다.

```rust
Window::new().chrome(Chrome::FullSize)
```

- **`Chrome::FullSize`**: 콘텐츠가 창 맨 위에서 시작하고, Renderer는 바를 찾지 않으며 캡션 띠를 남기지 않습니다. 창 버튼(macOS 신호등, Windows 캡션 버튼)은 그대로 그 자리에 그려집니다. 그 밖은 `Chrome::Modern`과 같습니다(19.5, 19.7).
- **`WindowSafeArea { top, leading, trailing, bottom }`(dp)**: 창 버튼과 겹치지 않으려면 애플리케이션이 비워야 하는 자리입니다. macOS는 `top`이 캡션 높이, `leading`이 신호등 묶음이 차지하는 폭이고 `trailing`은 0입니다. Windows는 `top`이 캡션 높이, `trailing`이 캡션 버튼 셋의 폭(Windows의 값 46dp x 3 = 138dp이고 어느 디자인 시스템에서나 같습니다, 19.5, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))이고 `leading`은 0입니다. Linux는 그 창 관리자 배치를 따릅니다. Renderer가 버튼을 그리는 Linux 창에서는 그 데스크톱의 버튼이 오른쪽 끝에 있으므로 `trailing`이 그 묶음의 폭이고 `leading`은 0입니다. 값은 DPI와 타이틀바 모드(19.7)를 반영합니다. 데스크톱 창의 `bottom`은 0입니다. iOS와 Android에서는 `leading`과 `trailing`이 0이고 `top`과 `bottom`이 시스템 막대의 높이입니다(21.2.3, 20.9.1). 브라우저에서는 전부 0입니다.
- **전달**: Renderer는 창 크기를 Host에 알릴 때 같은 기록에 이 값들을 함께 싣고, 값이 바뀔 때(창 모드, DPI, 최대화) 다시 보냅니다. 추가 전용이고 스키마 해시가 움직입니다. Host 쪽 읽는 방법은 dioxus-compose가 둡니다.
- **기본 드래그 영역**: `FullSize`에서 창 맨 위 `top` 높이의 띠 가운데 상호작용 위젯이 없는 곳은 창을 끄는 영역입니다(19.2의 드래그 규칙과 같습니다). 애플리케이션은 노드에 `WindowDrag(bool)` 모디파이어를 달아 그 노드를 드래그 영역으로 만들거나(true) 빼낼 수 있습니다(false).
- **macOS**: 창은 이미 콘텐츠를 타이틀바 아래까지 그리고 타이틀바를 투명하게 둡니다(19.1). 이 모드는 Renderer의 배치 규칙만 바꾼다는 판단이며, 포크의 창 코드 변경이 필요 없음을 테스트로 확인합니다. 필요하다고 드러나면 19.8대로 포크가 먼저입니다.
- **바의 높이 (이슈 #1302)**: `Window::title_bar_height(dp)`(속성 `WindowTitleBarHeight`, 속성 태그 281, f32, 기본 없음)로 앱이 자기 바의 높이를 알립니다. macOS의 `FullSize` 창에만 쓰입니다. 신호등의 세로 가운데가 그 높이의 가운데에 오고, `WindowSafeArea.top`과 기본 드래그 띠가 그 높이를 따릅니다. `leading`은 그대로입니다. 28dp보다 작거나 고른 타이틀바 모드의 시스템 높이보다 크면 가까운 끝으로 맞춥니다(28은 제안값, 재지 않음). 창 모서리 반경은 바뀌지 않습니다. Windows와 Linux에서는 무시합니다. 창 버튼의 크기와 자리가 그 플랫폼의 것이기 때문입니다(19.5). 공개 API만 씁니다. `[leader 승인, 2026-12-26, 이슈 #1302]`

수용 기준:

1. `FullSize`로 연 창에서 루트의 첫 자식이 창 맨 위(y=0)에서 시작하고, 바가 없어도 캡션 띠가 남지 않습니다. macOS, Windows, Linux.
2. `WindowSafeArea`가 macOS에서 `leading>0, trailing=0`, Windows에서 `trailing>0, leading=0`이고 `top`이 캡션 높이와 같습니다. DPI 100/150/200%에서 dp 값이 같습니다.
3. 창을 최대화하거나 타이틀바 모드를 바꾸면 새 값이 Host에 도착합니다.
4. 맨 위 띠의 빈 곳을 끌면 창이 움직이고, 버튼 위에서는 움직이지 않습니다. `WindowDrag(false)`를 단 노드 위에서는 움직이지 않고, `WindowDrag(true)`를 단 노드 위에서는 그 띠 밖이어도 움직입니다.
5. `FullSize`를 고르지 않은 앱은 지금과 같습니다.
6. macOS 전체 화면에서는 툴바 띠가 없고 `WindowSafeArea`의 `top`이 0이며, 전체 화면을 나오면 둘 다 돌아옵니다. Kotlin/Native와 GraalVM 창 모두 그렇습니다 `[leader, 2026-12-04, 이슈 #1170]`(fr19_macos_full_screen_drops_the_toolbar_band).
7. macOS에서 36을 준 창은 신호등의 가운데가 18, `top`이 36입니다. 크기를 바꾸거나 전체 화면을 나온 뒤에도 같습니다. 주지 않으면 지금과 같습니다. Kotlin/Native와 GraalVM 창 모두 그렇습니다(fr19_macos_the_window_buttons_centre_in_the_bar_height).

#### 19.5 창 버튼의 모양은 운영체제가 정합니다

**[leader, provisional] (darkpyonix leader, 2026-11-16; owner rule) 창 버튼은 디자인 시스템이 아니라 실제 운영체제를 따릅니다.** Windows에서는 어느 디자인 시스템이든 Windows 11의 캡션 버튼을 그립니다. 각 46×32dp이고 오른쪽 끝에 최소화·최대화·닫기 순서로 붙으며, 최대화 버튼은 포크의 네이티브 히트 테스트가 `HTMAXBUTTON`을 돌려주는 자리, 곧 Snap Layouts가 열리는 자리에 있습니다. Linux에서는 그 데스크톱의 버튼을 그립니다. GNOME 세션은 Adwaita, KDE 세션은 Breeze, 그 밖의 세션은 Deepin의 버튼입니다. macOS는 시스템이 신호등을 그리고 Renderer는 아무것도 그리지 않습니다(19.1). Apple 디자인 시스템(Cupertino, Liquid Glass)을 고른 애플리케이션이 Windows와 Linux에서 신호등을 얻던 것이 이 규칙이 고치는 것입니다. Windows에서 그 신호등은 왼쪽에 그려졌지만 네이티브는 오른쪽 끝의 138dip을 버튼으로 답했으므로, 보이는 버튼은 눌리지 않고 보이지 않는 버튼이 오른쪽에 있었습니다.

구현 자리는 `ComponentRules.caption()`이고, 어느 시스템의 규칙을 물을지는 플랫폼이 고릅니다. Windows는 Fluent 2의 캡션, Linux는 그 데스크톱의 디자인 시스템의 캡션입니다. 답하는 값: 버튼이 붙는 끝, 버튼의 너비와 높이, 모양, 각 버튼의 기본 채움과 호버 채움, 글리프 색과 두께, 쉬는 상태에서 글리프를 그리는지, 간격과 가장자리 여백, 제목 정렬. 붙는 끝, 너비와 높이, 모양, 간격과 가장자리 여백, 글리프 두께는 그 플랫폼의 값입니다. 채움과 글리프의 색은 애플리케이션이 고른 디자인 시스템의 토큰을 그 플랫폼의 규칙대로 씁니다. 제목 정렬은 막대의 일이므로 계속 애플리케이션의 디자인 시스템이 답합니다. Renderer가 창 버튼을 그리지 않는 플랫폼(macOS, iOS, Android, 브라우저)에서는 디자인 시스템 자신의 답이 남지만 그려지지 않습니다.

수용 기준:

1. Windows: 일곱 디자인 시스템(Cupertino와 Liquid Glass를 포함해) 어느 것을 고른 창이든 각 46×32dp 버튼 셋이 오른쪽 끝에 최소화·최대화·닫기 순서로 놓이고, 최대화 버튼은 창 오른쪽 끝에서 46dp부터 92dp까지, 위에서 32dp 안에 있어 네이티브가 `HTMAXBUTTON`을 돌려주는 사각형과 같습니다. `WindowSafeArea`는 `leading=0`, `trailing=138`입니다(`fr19_5_windows_draws_windows_caption_buttons_under_every_design_system`).
2. Linux: GNOME, KDE, 그 밖의 세션에서 일곱 디자인 시스템 어느 것을 고른 창이든 각각 Adwaita, Breeze, Deepin의 버튼 모양과 크기와 간격으로 오른쪽 끝에 놓이고, `WindowSafeArea`는 `leading=0`, `trailing`이 그 묶음의 폭입니다(`fr19_5_linux_draws_the_desktops_caption_buttons_under_every_design_system`).
3. macOS: Apple 디자인 시스템이든 아니든 Renderer가 창 버튼을 그리지 않고, `WindowSafeArea`는 시스템이 잰 신호등의 폭을 `leading`에 싣고 `trailing=0`입니다(`fr19_5_macos_leaves_the_traffic_lights_to_the_system`).
4. 플랫폼 자신의 디자인 시스템(Windows의 Fluent 2, GNOME의 Adwaita, KDE의 Breeze, 그 밖의 Linux의 Deepin)을 고른 창의 버튼은 이 규칙 전과 같습니다(`fr19_5_the_platforms_own_design_system_draws_the_caption_it_drew_before`).

버튼의 **순서는 붙는 끝을 따라갑니다**. 앞쪽 끝은 닫기·최소화·확대, 뒤쪽 끝은 최소화·최대화·닫기입니다. 같은 줄을 반대쪽으로 옮기기만 하면 읽는 사람이 최소화를 찾는 자리에 닫기가 놓입니다.

글리프는 아이콘 세트가 아니라 직접 그립니다. 창을 닫는 버튼은 글꼴이 없어서 글리프가 비는 것을 감당할 수 없는 자리입니다.

- **2026-09-22: 가장자리 크기 조절이 들어왔습니다.** 장식 없는 창의 여덟 가장자리에 포인터 굵기의 보이지 않는 띠를 두고, 끄는 만큼 창의 경계를 다시 계산합니다. 앞쪽 가장자리를 끌면 크기와 위치가 함께 움직여서 반대쪽 가장자리가 제자리에 남고, 최소 크기에 닿으면 크기와 함께 위치도 멈춥니다. 크기만 고정하면 창이 줄어들기를 멈춘 뒤에도 계속 미끄러지기 때문입니다.
- **다만 이 화면은 macOS에서 확인할 수 없습니다.** 굵은 띠가 붙는 것은 장식 없는 창뿐이고 macOS는 진짜 타이틀바를 유지하므로, 이 기능이 실제로 손에 닿는지는 Windows와 Linux에서만 확인됩니다. 그래서 잘못될 수 있는 쪽, 즉 경계를 다시 계산하는 부분을 순수 함수로 떼어 테스트로 고정했습니다. 포인터 입력이 그 함수에 제대로 닿는지는 아직 사람이 확인하지 않았습니다.
- **2026-09-22: 19.3의 `with_window`가 들어왔습니다.** `SetWindow`는 `SetTheme` 옆의 레코드이고, Renderer는 창을 세우기 전에 Host를 시작해 첫 배치에서 그것을 읽은 다음 그 값으로 창을 만듭니다. 경계 함수는 하나도 바뀌지 않았고 `Chrome` enum과 `Window` 타입과 디코더는 전부 코드젠이 만들었습니다(FR-7). 19.4의 5번이 이제 도달 가능합니다.

#### 19.6 Windows 캡션 구현 기록

- **2026-09-24: 프레임을 유지한 채 캡션을 되찾는 방식이 들어왔습니다.** 그 전까지 Windows는 시스템 타이틀바를 그대로 쓰고 있었고, 코드에는 "이렇게 하는 것이 옳지만 확인할 수 없는 플랫폼의 네이티브 작업이라 미룬다"는 주석이 붙어 있었습니다. 미룬 판단을 코드와 문서에 적어 둔 것이 잘못이었습니다.
- 네이티브 진입점이 창 절차를 바꿔 끼웁니다. 창은 AWT가 자기 스레드에서 나중에 만들므로, Kotlin과 이 파일 사이에 손으로 쓴 다리를 놓지 않기 위해 진입점이 스레드 하나를 띄워 `SunAwtFrame` 클래스의 우리 창이 나타나기를 기다린 뒤 한 번 바꿔 끼웁니다. 실패하면 평범한 시스템 타이틀바가 남습니다. 더 나쁜 모습이고 동작하는 창이므로 시작을 거부할 일이 아닙니다.
- 캡션 띠의 버튼 자리는 클라이언트 영역으로 남기고 나머지는 `HTCAPTION`을 돌려줍니다. 그래서 끌기, 두 번 눌러 최대화, 오른쪽 눌러 시스템 메뉴가 전부 시스템 것으로 돌아옵니다.
- **Snap Layouts의 최대화 버튼 호버 플라이아웃은 아직 없습니다.** 그것은 `HTMAXBUTTON`을 최대화 버튼의 사각형에서만 돌려줘야 하는데, 그 사각형은 디자인 시스템이 정하고 Kotlin이 압니다. 네이티브가 그것을 알려면 Kotlin에서 네이티브로 값을 보내는 경로가 필요하고 지금은 없습니다. 끌어서 스냅하는 것과 키보드 스냅은 프레임이 그대로이므로 동작합니다.
  - [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md) 최대화 버튼의 사각형은 이제 디자인 시스템이 아니라 Windows가 정합니다(19.5). 포크의 `win32_caption.h`가 오른쪽 끝에서 두 번째 46dip에서 `HTMAXBUTTON`을 돌려주고, Renderer는 어느 디자인 시스템에서나 최대화 버튼을 그 자리에 그리므로, Kotlin에서 네이티브로 사각형을 보내는 경로가 필요하지 않습니다. Renderer가 네이티브에 알려 주는 것은 캡션 띠의 높이뿐입니다.

#### 19.8 데스크톱 창 코드는 Compose의 포크가 가집니다 (`Agreed`)

INTENT D19가 Compose 자체를 고치는 일을 `thisisthepy/compose-multiplatform-core-extended`(브랜치 `extended`)로 옮겼고, 데스크톱 창은 그 일에 속합니다. Rust와 무관하고, Python에서 Compose를 쓰는 다른 프로젝트도 같은 창을 필요로 합니다. **아래 창 코드의 주인은 포크이고, 이 저장소에서 포크로 옮기는 중입니다.**

- Windows 캡션 되찾기(19.1, 19.6)와 캡션의 색 (`renderer_entry.c`, `WindowChrome.kt`)
- Windows DPI 인식 선언
- 크기를 바꾸는 동안 그리기, 끄는 도중에도 내용이 창 크기를 따라 그려지는 것 (`WindowResize.kt`, `ResizeSync.kt`, `WindowFrames.kt`, `win32_resize.h`, NFR-9)
- 창 아이콘(19.3, `WindowIcon.kt`)
- 툴킷 없는 창: AWT 없이 렌더러가 여는 Win32, X11, AppKit 창(`win32_window.c`, `x11_window.c`, `appkit_window.m`, NFR-14)
- Kotlin/Native 데스크톱 창: 렌더러의 `macos/`, `linux/` 모듈과 D18의 `windows/` 모듈의 창 부분
- 이슈 #26이 함께 꼽는 것: GraalVM native-image에서 AWT를 걷어내는 경로, macOS 창 재질(FR-29)

지금 이 코드는 포크의 `extended/window/` 모듈(`common`, `windows-shared`, `native/macos`, `native/linux`, `graalvm`)로 옮겨졌고, 이 저장소의 중복 사본은 지워졌습니다(`ffa9cd60`). 이 저장소에는 포크가 내놓는 창을 부르는 연결 코드만 남고, 창에 관한 변경은 포크의 커밋으로 들어갑니다.

수용 기준 (이슈 #26):

1. 지금 이 저장소가 창에 대해 돌리는 검사(19.4, 19.7의 수용 기준, 그리고 `scripts/tests/`의 창 검사: 캡션 기하, Win32와 X11 창 배치, 크기 조절 중 그리기)가 포크의 샘플(`compose-multiplatform-extended`의 hello 앱)에 대해 같은 결과로 통과합니다. 캡션의 색과 크기 조절 중 그리기가 그 샘플에 지금 없는 것이 이 이전이 끝나지 않았다는 표시입니다.
2. 그 확인을 화면 배율 100%와 200%에서 각각 하고, 각 배율의 스크린숏을 기록합니다.
3. 옮긴 뒤 compose-rust의 샘플이 포크의 창으로 같은 검사를 통과하고, 이 저장소의 창 사본이 지워집니다.
4. **크기를 바꾸는 동안 화면에 나오는 프레임은 모두 그 순간의 창 크기로 Skia가 그린 프레임입니다.** 측정 기준은 "현재 창 크기와 다른 크기로 그려진 프레임의 비율 = 0"입니다. 배경색으로 빈 곳을 가리는 것, 이전 프레임을 늘리는 것, 이전 프레임을 그대로 보여 주는 것은 모두 실패입니다. 이 기준은 macOS, Linux, Windows의 Kotlin/Native 경로와 GraalVM 경로 모두에 같게 적용되고, 일치 시험(`parity/`)의 리사이즈 항목도 이 비율로 판정합니다. Windows에서는 끌어서 크기를 바꾸는 동안 창이 그 크기로 Skia 래스터 그리기를 DIB에 마치고 `BitBlt`으로 창의 리디렉션 표면에 옮긴 뒤에 크기 변경 메시지(`WM_SIZE`)를 돌려줍니다. 끌기가 끝나면(`WM_EXITSIZEMOVE`) 다시 GPU 스왑체인으로 그립니다.

### FR-20 반응형 레이아웃 기반 (창 크기 클래스) (`Done`)

UI는 Rust가 저작하지만 측정은 Kotlin이 합니다. 그래서 지금은 Host 컴포넌트가 "폰에서는 한 열, 태블릿에서는 두 열, 데스크톱에서는 사이드바"라고 말할 방법이 전혀 없습니다. 브레이크포인트도, 크기 클래스도, 폭을 알아낼 경로도 없습니다. 폰/태블릿/데스크톱 적응은 그 위에 얹는 것이고, 이 요구사항은 그 바닥을 만듭니다.

#### 20.1 크기 클래스

Material 3 window size class를 그대로 따릅니다. 경계는 폭 기준 600dp와 840dp, 높이 기준 480dp와 900dp입니다.

| 폭 클래스 | 폭 | 대표 기기 |
|---|---|---|
| `Compact` | < 600dp | 세로 방향 폰 |
| `Medium` | 600dp 이상 840dp 미만 | 가로 폰, 세로 태블릿, 작은 창 |
| `Expanded` | 840dp 이상 | 태블릿 가로, 데스크톱 창 |

| 높이 클래스 | 높이 | 대표 상황 |
|---|---|---|
| `Compact` | < 480dp | 가로로 누운 폰 |
| `Medium` | 480dp 이상 900dp 미만 | 세로 방향 폰, 가로로 누운 태블릿, 보통 크기의 창 |
| `Expanded` | 900dp 이상 | 세로 방향 태블릿, 키가 큰 데스크톱 창 |

독자적인 경계를 만들지 않는 이유는 이 숫자들이 이미 Compose, Android, 그리고 이 프로젝트가 기본으로 삼는 디자인 시스템의 가이드라인과 같은 값이기 때문입니다. 다른 값을 쓰면 Renderer 쪽 Compose 컴포넌트의 적응 동작과 Host 쪽 분기가 서로 다른 지점에서 바뀌고, 그 어긋남은 화면에서 바로 보입니다. 높이 기준 클래스(480dp/900dp)도 같은 표에서 나온 값이므로 같이 도입합니다. 한동안 "쓰는 곳이 없다"는 이유로 빼 두었는데, 가로로 누운 전화기에서 세로로 긴 레이아웃을 접는 것이 바로 그 쓰임이고, 폭만으로는 그 상황과 작은 창을 구별할 수 없습니다. 이벤트는 폭 클래스와 같은 레코드에 실어 보냅니다.

폭 클래스는 **폭만**, 높이 클래스는 **높이만** 보고 정합니다. 한 축이 다른 축의 결정에 끼어드는 일은 없고, 둘은 한 레코드에 같이 실려 올라갑니다. 레이아웃이 읽는 것은 보통 둘 중 하나뿐이며, 둘 다 읽어야 하는 자리는 가로로 누운 폰처럼 폭만으로는 작은 창과 구별되지 않는 경우입니다.

#### 20.2 범위: 창 단위만

크기 클래스는 **창 하나에 하나**입니다. 루트 콘텐츠가 측정된 크기가 곧 그 창의 크기입니다.

컨테이너 단위(임의의 노드가 자기 폭을 아는 것)는 FR-28입니다. 비용이 걱정이라 미뤄 두었는데, 그 비용은 **구독한 노드에만** 붙습니다. 아무도 구독하지 않으면 지금과 한 바이트도 다르지 않고, 그 성질을 수용 기준으로 못박습니다. 이 이벤트의 `node_id` 자리를 그대로 써서 특정 노드의 크기를 싣고, 루트는 계속 `node_id = 0`입니다.

#### 20.3 와이어 형태

Renderer에서 Host로 올라가는 **이벤트 레코드 한 종류**를 추가합니다. 두 번째 전달 수단을 만들지 않습니다.

| 태그 | 이벤트 | 페이로드 |
|---|---|---|
| 17 | `WindowSizeChanged` | width_dp (f32), height_dp (f32), size_class (u32), height_class (u32) |

- 태그 8-15는 FR-18.1이 제스처로 예약했고 16은 `ValueChanged`이므로, 이어지는 첫 자리인 17을 씁니다.
- 레코드는 고정 32바이트입니다. 공통 머리 16바이트(tag, record_len, node_id, handler_id) 뒤에 width_dp, height_dp, size_class, height_class가 각각 4바이트입니다. 가변 부분도, 문자열 참조도 없습니다.
- 창의 크기를 알리는 이벤트는 `node_id = 0`(루트), `handler_id = 0`입니다. 이 이벤트는 핸들러가 소유하지 않습니다. Host는 핸들러 조회 없이 처리하고, 배치를 돌려줍니다. 같은 레코드가 특정 노드의 크기도 나르며, 그쪽은 FR-28이 정합니다.
- `size_class`와 `height_class`는 둘 다 `Compact=0, Medium=1, Expanded=2`인 닫힌 열거형이고 스키마 해시에 들어갑니다. 모르는 값은 `ProtocolError`입니다. 두 축이 같은 세 이름을 쓰는 것은 같은 표에서 나왔기 때문이며, 경계가 되는 숫자만 다릅니다.
- dp 단위입니다. 픽셀도, 화면 좌표도 보내지 않습니다. 밀도 변환은 Renderer가 합니다(FR-18의 좌표 규칙과 같습니다).

#### 20.4 보내는 시점

Renderer는 **클래스가 실제로 바뀔 때만** 보냅니다.

- 루트 콘텐츠가 측정되는 곳에서 폭과 높이를 읽고, 직전에 보낸 두 클래스와 비교합니다. 둘 다 같으면 아무것도 하지 않습니다. 한쪽만 바뀌어도 한 번 보내고, 둘 다 바뀌어도 한 번입니다. 두 클래스가 한 레코드에 있으므로 나눠 보낼 이유가 없습니다.
- 창을 잡고 끄는 동안 레이아웃 패스는 초당 수십 번 일어납니다. 패스마다 이벤트를 보내면 그만큼 VirtualDom을 돌게 되고, 이는 NFR-9 위반입니다.
- **양쪽의 시작 상태는 두 축 모두 `Compact`입니다.** Host는 아무것도 받기 전에 `Compact`/`Compact`를 들고 있고, Renderer도 마지막으로 보낸 두 클래스를 그렇게 두고 시작합니다. 그래서 600dp보다 좁고 480dp보다 낮게 열린 창은 첫 측정에서도 아무것도 보내지 않습니다. 이미 서로 같은 값을 알고 있는데 그것을 한 번 더 보내는 것은 정의상 불필요한 경계 호출이고, 그 호출은 VirtualDom을 한 번 돌립니다.
- 창이 그보다 넓거나 높게 열리면 첫 측정에서 한 번 보냅니다. Host가 실제 크기를 알게 되는 시점은 그때입니다. 세로 방향 폰처럼 좁지만 높은 창도 여기에 해당하며, 그 한 번은 Host가 모르는 것을 알리는 호출이지 이미 아는 것을 되풀이하는 호출이 아닙니다.
- 새 Host는 `Compact` 기본값에서 시작합니다. 한 프로세스에서 Host를 다시 만들어도 두 시작 상태가 어긋나지 않습니다.
- 클래스가 같고 dp만 바뀐 경우는 보내지 않습니다. 따라서 Host가 보는 dp 값은 **마지막 클래스 전환 시점의 값**입니다. 픽셀 단위로 따라오는 dp가 필요한 레이아웃은 Compose 쪽에서 하는 일이고, 그것을 Host로 올리면 프레임마다 VirtualDom을 도는 것과 같습니다.

#### 20.5 비용

- **추가 지연 프레임 없음**: 이벤트는 기존 동기 dispatch 경로를 그대로 타고, 그 호출이 돌려준 배치가 같은 프레임에 적용됩니다. 큐도, 프레임 지연도 없습니다.
- **정상 상태 할당 없음**: Host 쪽 구독 목록은 컴포넌트가 훅을 처음 부를 때만 자라고, 이벤트 처리 경로는 할당하지 않습니다. Renderer 쪽 비교는 마지막 클래스 하나를 들고 있는 것이 전부이며, 레이아웃 패스마다 객체를 만들지 않습니다.

#### 20.6 Host API

```rust
let window = use_window_size();
if window.class == WindowSizeClass::Expanded { /* 사이드바 */ }
```

- `use_window_size()`는 Dioxus 훅 관례를 따릅니다(PR-7). 현재 클래스와 dp 값을 담은 `WindowSize`를 돌려주고, 클래스가 바뀌면 그 훅을 부른 컴포넌트만 다시 렌더링합니다.
- 구독은 훅 상태의 수명을 따릅니다. 컴포넌트가 사라지면 구독도 사라집니다.
- dp만 바뀌고 클래스가 그대로면 아무 컴포넌트도 다시 렌더링되지 않습니다(20.4에 따라 이벤트 자체가 오지 않습니다).

#### 20.7 수용 기준

1. 599dp에서 601dp로 창을 넓히면 `WindowSizeChanged` 이벤트가 **정확히 한 번** 발생합니다.
2. `Compact` 크기로 열린 창은 첫 측정에서 이벤트를 보내지 않습니다.
3. 300dp에서 599dp까지 같은 클래스 안에서 크기를 바꾸는 동안 이벤트가 **한 번도** 발생하지 않습니다.
4. 28바이트 고정 레코드가 Rust와 Kotlin 양쪽에서 같은 바이트로 인코딩되고 디코딩됩니다(프로토콜 벡터).
5. `use_window_size()`를 쓴 컴포넌트가 클래스 전환에서 다시 렌더링되고, 그렇지 않은 형제는 다시 렌더링되지 않습니다.
6. 알 수 없는 `size_class` 값은 `ProtocolError`가 되고 프로세스가 죽지 않습니다.

#### 20.8 크기 변화도 받는 창 (`Agreed`, 이슈 #467, 감독자 승인)

20.4의 규칙은 클래스(와 19.9의 안전 영역)가 바뀔 때만 `WindowSizeChanged`를 보냅니다. 창 크기로 페이지를 짜는 Host(HTML과 CSS 호스트)는 클래스 안에서 1280x820이 1000x620으로 줄어도 다시 배치할 수 없습니다. `window_size()`가 마지막 클래스 변경 때의 크기를 계속 돌려주기 때문입니다.

- **옵트인**: `Window` 노드의 불리언 속성 `report_size`(AttrKey 127, 기본 `false`). Rust에서는 `Window(on_close).report_size(true)`입니다. `Window` 노드가 없는 암묵적 단일 창(루트, 이슈 #479)은 창 설정의 `report_size`로 옵트인합니다. Rust에서는 `Window::new().with_report_size(true)`이고, `SetWindow` 레코드의 플래그 워드에 비트 하나를 더해 싣습니다(레코드 길이는 그대로, 끈 창의 바이트도 그대로입니다).
- **켠 창**: 클래스와 안전 영역이 그대로여도, 창의 폭 또는 높이가 **반올림한 dp**로 바뀌면 같은 `WindowSizeChanged`를 보냅니다. 레코드와 이벤트 태그는 바뀌지 않고 이미 실린 `width_dp`, `height_dp`가 새 크기입니다.
- **반올림 규칙**: 폭과 높이를 각각 가장 가까운 정수 dp로 반올림합니다(0.5는 올림). 직전에 보낸 값과 반올림한 값이 같으면 보내지 않으므로 1dp 미만의 흔들림은 무시합니다. `Float`를 그대로 비교하지 않습니다. 보내는 `width_dp`와 `height_dp`는 반올림하지 않은 측정값입니다.
- **끈 창**: 지금과 한 바이트도 다르지 않습니다. 기본 동작, 호출 수, 할당이 그대로입니다.
- **비용**: 켠 창은 드래그로 크기를 바꾸는 동안 정수 dp가 바뀔 때마다 Host 호출이 한 번 늘 수 있습니다. 창 크기로 짜는 Host만 켭니다.
- 스키마 해시가 움직입니다(속성 하나 추가, 추가 전용).

수용 기준:

1. `report_size(true)`인 창은 같은 클래스 안에서 1280x820에서 1000x620으로 줄이면 `WindowSizeChanged`를 받고, 그 `width_dp`, `height_dp`가 새 크기입니다(`fr20_8_opted_in_window_reports_dp_change_inside_a_class`).
2. 기본(`false`)인 창은 같은 클래스 안의 크기 변화에 이벤트를 보내지 않습니다. 20.7의 3번이 그대로 통과합니다(`fr20_8_default_window_still_reports_only_class_change`).
3. 켠 창에서 반올림한 dp가 같은 변화(1dp 미만)는 이벤트를 보내지 않고, 정수 dp가 하나 바뀌면 한 번만 보냅니다(`fr20_8_opted_in_window_ignores_sub_dp_jitter`).
4. 암묵적 단일 창이 `with_report_size(true)`로 열렸으면 같은 클래스 안의 1280x820에서 1000x620 변화에도 `WindowSizeChanged`를 받습니다(시험 이름 fr20_8_implicit_root_window_reports_dp_change_inside_a_class).
5. `with_report_size`를 부르지 않은 암묵적 단일 창은 지금과 같고, `SetWindow` 레코드의 바이트도 같습니다(시험 이름 fr20_8_implicit_root_window_default_is_byte_identical).
6. `SetWindow`의 플래그 워드에서 쓰이지 않는 다른 비트는 여전히 `ProtocolError`입니다(시험 이름 fr20_8_set_window_rejects_unknown_flag_bits).

#### 20.9 안전 영역은 알려지는 때 도착합니다 (`Agreed`, 이슈 #468, 감독자 승인)

`Chrome::FullSize`의 `WindowSafeArea`(19.9)는 창이 화면에 뜬 뒤에야 알 수 있는 값입니다(타이틀바가 배치되어야 캡션 높이를 잽니다). 창 생성 직후에 한 번만 재면 0을 얻고, 크기를 바꾸지 않는 창은 영원히 0으로 남습니다. 컴팩트 폭(390x844)으로 연 창이 그 예입니다.

- Renderer는 창이 뜬 뒤 캡션을 다시 재서(제한된 횟수), 값이 알려지면 기존 경로로 `WindowSizeChanged`를 보냅니다. 클래스가 그대로여도 안전 영역이 바뀌면 보내는 것은 19.9의 규칙 그대로입니다. 새 이벤트도 필드도 없습니다.
- 캡션을 재는 창 코드는 Compose 포크에 있습니다(19.8). 이 저장소는 그 커밋으로 핀을 옮기기만 합니다.

수용 기준:

1. 안전 영역만 바뀌어도 클래스가 같으면 `WindowSizeChanged`가 한 번 옵니다(`fr19_9_safe_area_change_alone_resends`).
2. macOS에서 `Chrome::FullSize`로 390x844 크기로 연 창이 크기를 바꾸지 않아도 곧 `top>0, leading>0`인 안전 영역을 받습니다. 사람 손으로 확인하는 항목입니다(창 코드는 포크에서 시험합니다).

#### 20.9.1 아래 안전 영역 (`Agreed`, 이슈 #843, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

`WindowSafeArea`에 `bottom: f32`(dp)가 더해지고, `WindowSizeChanged` 이벤트의 값 끝에 `safe_area_bottom: f32`가 붙습니다(앞 필드의 위치는 그대로). Renderer는 이 값을 `WindowInsets.safeDrawing`에서 키보드(ime)를 뺀 아래 값으로 잽니다: Android의 탐색 막대나 제스처 영역, iOS의 홈 표시기입니다. 데스크톱 창은 0입니다. 아래 값만 바뀌어도 클래스가 같으면 19.9의 규칙대로 `WindowSizeChanged`가 한 번 옵니다.

수용 기준:

1. 아래 안전 영역만 바뀌어도 `WindowSizeChanged`가 한 번 오고, 그 값의 `safe_area_bottom`이 새 값입니다(fr19_9_safe_area_change_alone_resends를 아래 값까지 넓힘).
2. 데스크톱 창은 `safe_area_bottom = 0`을 보냅니다(fr19_9_desktop_reports_no_bottom_safe_area).

#### 20.10 앱이 정한 폭 경계 (`Agreed`, 이슈 #301, [leader, 2026-11-21])

크기 클래스의 경계(600, 840dp)와 다른 폭에서 배치를 바꿔야 하는 화면이 있습니다. darkpyonix-ember의 목업은 560, 900, 1279px에서 CSS 미디어 쿼리로 배치를 바꿉니다. `current_window_size()`로 폭을 직접 비교하면 그 composable은 창 크기 보고가 올 때마다 다시 실행되므로, 경계를 넘을 때만 다시 실행되는 함수를 둡니다.

- **API**: `current_window_breakpoint(breakpoints: &[f32]) -> usize`. 폭 경계(dp)를 받아 현재 창 폭이 속한 구간 번호를 돌려줍니다. `compose_rust::runtime`에 `current_window_size()`와 나란히 있습니다.
- **구간 규칙**: 번호는 `width_dp >= b`인 경계 `b`의 개수입니다. 폭이 경계와 같으면 그 경계 위의 구간입니다(`WindowSizeClass`와 같은 방향, CSS의 `min-width`). `[560, 900, 1279]`에서 559.9dp는 0, 560dp는 1, 900dp는 2, 1279dp는 3입니다. CSS의 `max-width: 560px`처럼 경계를 아래 구간에 넣는 쪽은 561처럼 한 칸 위의 값을 넘깁니다.
- **목록 다루기**: 번호가 개수이므로 목록의 순서는 결과를 바꾸지 않습니다. 유한하지 않은 값(NaN, 무한대)과 0 이하의 값은 세지 않습니다. 그런 값이 있거나 목록이 엄격한 오름차순이 아니면 패닉 없이 계산하고, 디버그 빌드에서만 그 호출 자리마다 한 번 경고합니다. 빈 목록은 늘 0입니다.
- **측정 전**: Renderer가 아직 아무것도 보고하지 않은 창의 폭은 0dp(20.4)이므로 번호는 0입니다. 0 이하의 경계를 세지 않는 것이 이 성질을 지킵니다.
- **다시 실행**: 그 함수를 부른 composable은 **구간 번호가 바뀔 때만** 다시 실행됩니다. 같은 구간 안의 크기 변화나 같은 구간 안의 클래스 변화로는 다시 실행되지 않습니다. 호출 자리마다 기억한 파생 상태(`derived_state_of`)가 창 크기를 읽고, composable은 그 번호만 읽습니다. 같은 호출 자리에 다른 목록을 넘기면 그 목록으로 다시 계산합니다.
- **다중 창**: 그 composable이 있는 창의 폭입니다(FR-53). 다른 창의 크기 보고로는 다시 실행되지 않습니다.
- **`report_size`는 켜지 않습니다**: 클래스 경계가 아닌 곳에서 번호가 바뀌려면 창이 같은 클래스 안의 크기 변화도 보내야 합니다. 그것은 20.8의 옵트인(`Window(report_size: true)`, 암묵적 창은 `Window::new().with_report_size(true)`)이고, 이 함수가 대신 켜지 않습니다. 드래그 중 정수 dp마다 Host 호출이 느는 비용은 앱이 고르는 것이기 때문입니다. 켜지 않은 창에서는 클래스나 안전 영역이 바뀌어 보고가 올 때만 번호가 갱신되고, 그때의 폭으로 계산합니다.
- 와이어, 스키마, Renderer는 바뀌지 않습니다. Host 함수 하나입니다.

수용 기준:

1. 암묵적 창을 `with_report_size(true)`로 열고 `current_window_breakpoint(&[560.0, 900.0, 1279.0])`를 읽으면, 폭 559.9/560/899/900/1278.9/1279dp의 보고에서 0/1/1/2/2/3입니다(fr20_10_breakpoint_index_follows_the_window_width).
2. 그 composable은 폭을 700dp에서 880dp까지 1dp씩 넓히는 동안(840dp의 클래스 전환 포함) 다시 실행되지 않고, 900dp에 이르면 한 번 다시 실행됩니다. 같은 창에서 이 함수를 읽지 않는 형제는 어느 보고에서도 다시 실행되지 않습니다(fr20_10_reader_reruns_only_on_a_bucket_change).
3. 두 창에서 각 composable이 자기 창의 폭으로 번호를 얻고, 한 창의 보고는 다른 창의 composable을 다시 실행하지 않습니다(fr20_10_breakpoint_reads_its_own_window).
4. 측정 전 번호는 0이고, 경계 목록이 비어 있으면 어느 폭에서나 0입니다(fr20_10_breakpoint_defaults_to_zero).
5. `[1279, 560, 900]`처럼 순서가 섞인 목록은 정렬한 목록과 같은 번호를 주고, NaN, 무한대, 0 이하의 값은 세지 않으며, 어느 경우에도 패닉하지 않습니다(fr20_10_breakpoint_list_order_and_bad_values).

### FR-21 탐색, 시트, 일시 메시지 (`Agreed`)

FR-15.2의 코어 어휘 29개로는 애플리케이션이 세 가지를 말할 수 없습니다. 화면을 목적지로 나누는 것(탐색), 화면 위에 임시로 무언가를 덮는 것(시트), 그리고 "했습니다"라고 알리는 것(일시 메시지)입니다. 셋 다 없어서는 안 되는 부류이고, 셋 다 FR-15.3에서 한 번 제외됐거나 아예 논의되지 않았습니다.

특히 탐색은 FR-20이 만든 창 크기 클래스가 존재하는 이유 그 자체입니다. FR-20은 Host에게 `use_window_size()`를 줬지만, 그 값으로 만들 수 있는 것을 하나도 주지 않았습니다.

#### 21.1 FR-15.3의 제외를 되짚습니다

FR-15.3은 `NavigationBar`를 "모바일 고유. Android와 iOS에만 있고 데스크톱 세 시스템에 공통 개념이 없습니다"라며, `BottomSheet`를 "Material 고유 어휘"라며 제외했습니다. 두 판단 모두 **위젯 이름을 기준으로 삼았기 때문에** 틀렸습니다.

공통인지 따져야 할 대상은 `NavigationBar`라는 컴포넌트가 아니라 **"목적지 집합 중 하나가 선택되어 있다"는 개념**입니다. 그 개념은 여섯 시스템 모두에 있습니다.

| 시스템 | 좁은 창 | 중간 창 | 넓은 창 |
|---|---|---|---|
| Material 3 | `NavigationBar` | `NavigationRail` | `PermanentNavigationDrawer` |
| Apple | 탭 바(iOS) | 탭 바 또는 사이드바 | 사이드바(`NSSplitViewController`) |
| Fluent 2 | `NavigationView` minimal | `NavigationView` compact | `NavigationView` expanded |
| GNOME | `AdwViewSwitcherBar` | `AdwNavigationSplitView` 접힘 | `AdwNavigationSplitView` 펼침 |
| KDE Breeze | Kirigami 하단 액션 | 좁은 사이드바 | `KPageView` 사이드바 |
| Deepin | 하단 탭 | 사이드바 | 사이드바 |

Fluent의 `NavigationView`가 결정적입니다. 한 컴포넌트가 폭에 따라 세 가지 표시 모드를 스스로 고릅니다. "데스크톱에 공통 개념이 없다"가 아니라, 데스크톱 시스템들은 **이미 그것을 폭에 따라 달라지는 하나의 개념으로 취급하고 있었습니다.**

시트도 같습니다. Material의 bottom sheet, Apple의 `UISheetPresentationController`, Fluent의 `Sheet`/`TeachingTip`, GNOME의 `AdwBottomSheet`, Kirigami의 `OverlayDrawer`. 화면 가장자리에서 밀려 들어오는 임시 표면은 여섯 시스템 모두의 어휘입니다.

따라서 FR-15.3의 해당 두 줄을 철회하고, 여기서 코어 어휘로 편입합니다. 나머지 제외 항목(`Chip`, `FAB`, `Grid`, `RichText`)은 그대로 둡니다.

#### 21.2 탐색은 위젯 셋이 아니라 개념 하나입니다

**Host는 `Navigation` 하나만 선언하고, 막대/레일/서랍 중 무엇으로 그릴지는 Renderer가 고릅니다.**

대안은 Host가 고르는 것, 즉 `use_window_size()`를 읽어 `NavigationBar`, `NavigationRail`, `Drawer` 세 위젯 중 하나를 `rsx!`에서 분기하는 방식입니다. 채택하지 않는 이유는 셋입니다.

1. **Renderer가 이미 폭을 압니다.** Host가 고르려면 폭이 경계를 한 번 올라갔다가 그 결과로 만들어진 트리가 다시 내려와야 합니다. 클래스가 바뀔 때마다 VirtualDom 전체가 돌고, 목적지 노드들이 전부 지워졌다가 다시 만들어집니다. Renderer가 고르면 같은 노드가 배치만 바꿉니다.
2. **경계가 좁아야 합니다(PR-2).** 세 위젯은 위젯 태그 셋, 속성 셋, Renderer 분기 셋입니다. 하나면 전부 하나입니다.
3. **이것이 이 프로젝트의 주장 그 자체입니다.** "선언 하나가 폰에서도 데스크톱에서도 그 플랫폼답게 나온다." 그 주장을 가장 잘 보여줄 자리에서 Host에게 분기를 시키면, 주장은 남지만 근거가 사라집니다.

네 표현 사이의 대응은 **디자인 시스템의 규칙**이지 고정값이 아닙니다(FR-14.1). Renderer의 `ComponentRules`가 크기 클래스를 받아 표현을 답합니다. 기본 대응은 `Compact→막대`, `Medium→레일`, `Expanded→서랍`이고, 어떤 시스템이 다르게 답해도 위젯 코드는 바뀌지 않습니다.

#### 21.2.1 치워둠 (`Agreed`)

**네 번째 표현은 목적지들이 화면에 없는 상태입니다.** 막대도 레일도 서랍도 아니고, 목적지를 부르는 버튼 하나만 남습니다. 버튼을 누르면 서랍이 페이지 위로 덮여 나오고, 목적지를 고르거나 바깥을 누르면 다시 치워집니다.

**Apple 계열에는 선택이 아니라 필수입니다.** 메모, 메일, Finder, 그리고 참조로 삼은 대화 애플리케이션까지, macOS의 사이드바는 전부 치워둘 수 있고 그 버튼은 창 좌상단에 있습니다. 치워둘 수 없는 사이드바는 그 플랫폼의 사이드바가 아닙니다. 레일이 이 자리를 대신할 수 없다는 것은 FR-21.2가 이미 말한 것과 같은 이유입니다. 아이콘에서 글자를 떼어낸 세로줄은 다른 언어의 답입니다.

- 와이어에 새로 실리는 것이 없습니다. `NavigationPresentation`은 Renderer 안의 열거형이고 Host는 여전히 `Navigation` 하나만 선언합니다.
- **치워졌는지 펼쳐졌는지는 Renderer의 상태입니다(D5).** 21.2의 마지막 항목이 이미 정한 규칙이 그대로 적용됩니다. Host 속성이 없고, 사용자가 사이드바를 여닫는 동안 경계를 넘는 것은 아무것도 없습니다.
- 버튼이 놓이는 자리와 모양은 디자인 시스템이 답합니다. 창 캡션을 쓰는 플랫폼에서는 창 버튼과 같은 줄입니다(FR-19.2).
- 서랍이 덮여 나올 때 페이지는 그대로 있습니다. 목적지를 고르는 것은 페이지를 바꾸는 일이고, 그 사이에 페이지가 사라졌다 나타나면 무엇이 바뀌었는지 볼 수 없습니다.

수용 기준:

1. Cupertino와 Liquid Glass에서 목적지를 가진 화면을 좁혀 가면, 서랍이 사라지고 그 자리에 목적지를 부르는 버튼 하나가 남습니다.
2. 그 버튼을 누르면 목적지들이 페이지 위로 나오고, 하나를 고르면 다시 치워지며, 고른 목적지가 선택된 상태로 남습니다.
3. 치워진 동안 페이지는 창 전체를 씁니다. 목적지들이 있던 폭이 빈 띠로 남지 않습니다.
4. 나머지 다섯 디자인 시스템의 대응은 바뀌지 않습니다.

**목적지는 데이터여야 합니다.** `Tabs`처럼 자식을 그대로 그리게 하면 안 됩니다. `Column { Icon, Text }`를 자식으로 받으면 Host가 이미 "아이콘 위에 라벨"이라는 배치를 정해 버린 것이고, 레일이 라벨을 작게 줄이거나 서랍이 아이콘 옆에 라벨을 놓는 결정을 Renderer가 할 수 없게 됩니다. 그래서 목적지는 라벨과 아이콘을 **속성으로** 싣는 전용 위젯 `NavigationItem`입니다.

- **자식 규약**: `Navigation`의 자식 중 `NavigationItem`인 것이 목적지이고, 나머지 자식이 그 화면의 내용입니다. 인덱스로 나누지 않는 이유는, 목적지 수가 조건에 따라 달라지는 순간 Host가 두 목록의 순서를 손으로 맞춰야 하기 때문입니다.
- **선택은 Renderer의 상태입니다(D5).** `SelectedIndex`(태그 42)가 초깃값과 바깥에서 들어온 변경을 주고, 목적지를 고르면 Renderer가 선택을 옮긴 뒤 그 목적지 자신의 `OnClick` 핸들러로 `Clicked`를 보냅니다. `Tabs`와 같은 규약이고 새 이벤트 태그가 없습니다.
- **서랍이 열려 있는지, 레일이 접혀 있는지는 Renderer의 상태입니다.** Host 속성이 없습니다. 창이 넓으면 서랍은 항상 보이고, 그 사실은 Host가 알 필요가 없습니다.

#### 21.3 시트

`Sheet`는 `Dialog`와 같은 오버레이이고, 같은 두 속성을 씁니다: `Open`(태그 40)이 Renderer의 열림 상태를 seed하고, `OnDismiss`(태그 41)가 사용자가 닫으려 했다는 사실을 한 번 알립니다. 자식이 내용입니다.

- **끌린 거리, 스냅 위치, 애니메이션은 경계를 넘지 않습니다(D5).** 사용자가 시트를 절반쯤 끌어내리는 동안 Rust는 아무것도 듣지 않습니다. 끝까지 내려가서 닫히면 그때 `OnDismiss` 한 번입니다.
- **어느 가장자리에서 들어오는지는 Renderer가 정합니다.** 좁은 창에서는 아래에서, 넓은 창에서는 옆에서 들어오는 것이 여섯 시스템의 공통 관행입니다. 탐색과 같은 이유로 이 선택도 `ComponentRules`가 크기 클래스를 받아 답합니다. Host에 `bottom: bool` 같은 속성을 두지 않습니다.

#### 21.3.1 가운데 시트 (FR-21.3a) (`Done, 이슈 #344`)

넓은 창에서 설정, 새 항목 만들기, 모니터처럼 **잠깐 다른 일을 하는 표면**은 가장자리에서 들어오는 서랍이 아니라 창 가운데에 뜨고, 그 뒤가 어두워집니다. Ember의 목업이 그렇게 그렸고, 오른쪽 서랍으로 그리면 같은 내용이 좁은 띠에 눌려 보입니다. 소유자의 결정입니다(2026-10-26, 질문 "가운데 모달(FR-21.3a)과 창 맨 위까지 쓰기(FR-19.8, Chrome::FullSize + WindowSafeArea)를 compose-rust SPEC에 넣는 것을 승인하시나요?"에 "둘 다 승인", 기록 #344, #345). 세부(폭은 일반 `max_width`, 전용 크기 등급 없음)는 같은 날 리더의 결정입니다.

- `Sheet`에 속성 두 개를 더합니다. `Presentation`(태그 206, u32): `Edge=0`(기본, 지금까지의 21.3), `Centered=1`. `MaxWidth`(태그 207, u32, dp): 가운데 시트의 최대 폭이고 0은 "디자인 시스템 기본값"입니다. 모니터처럼 넓은 시트도 같은 속성을 씁니다. 크기 등급을 따로 두지 않습니다.
- **`Centered`의 모양**: 창 가운데에 놓이고, 폭은 `MaxWidth`와 창 폭에서 양쪽 여백을 뺀 값 중 작은 쪽, 높이는 내용 높이와 창 높이에서 위아래 여백을 뺀 값 중 작은 쪽이며 넘치면 시트 안이 스크롤됩니다. 모서리 반경, 여백, 스크림의 색과 불투명도는 디자인 시스템이 정합니다(FR-14). 다크 테마에서도 스크림이 있습니다.
- **닫기**: 스크림을 누르거나 Esc를 누르면 `OnDismiss`가 한 번 갑니다(21.3과 같은 사건). 닫기 버튼은 내용이므로 애플리케이션이 둡니다.
- **포커스**: 시트가 열려 있는 동안 키보드 포커스는 시트 안을 돕니다. 닫히면 연 쪽으로 돌아갑니다.
- **좁은 창**: `Centered`여도 Compact 크기 클래스에서는 Renderer가 21.3의 가장자리 시트로 그립니다. 폰 폭에서 가운데 카드는 양옆이 남지 않습니다.
- **와이어**: 속성 태그 206, 207이고, 추가 전용이며 스키마 해시가 움직입니다.

수용 기준:

1. `Presentation=Centered`로 연 시트는 Expanded 창에서 가운데에 놓이고, 폭이 `MaxWidth`(0이면 디자인 시스템 값)를 넘지 않으며, 그 뒤에 스크림이 그려집니다. 라이트와 다크 둘 다(`fr21_centered_sheet_geometry`, `fr21_sheet_presentation_centered_emits_property`).
2. 스크림 클릭과 Esc가 각각 `OnDismiss`를 정확히 한 번 보냅니다(`fr21_centered_sheet_dismisses_on_scrim_and_escape`).
3. 시트가 열린 동안 Tab 이동이 시트 밖으로 나가지 않습니다(`fr21_centered_sheet_focus_trap_and_tab_cycle`).
4. 내용이 창보다 높으면 시트 안이 스크롤되고 시트 자체는 창을 넘지 않습니다(`fr21_centered_sheet_scrolls_taller_content`).
5. Compact 창에서는 같은 선언이 가장자리 시트로 그려집니다(`fr21_centered_sheet_falls_back_to_bottom_sheet_on_compact`).
6. `Presentation`을 말하지 않은 시트는 지금과 같습니다(`fr21_sheet_default_presentation_is_edge`).

#### 21.3.3 시트 손잡이와 아래 안전 영역 (`Agreed`, 이슈 #843, #914, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

- **손잡이.** 아래 시트의 손잡이(32x4dp, `ShapeRole.Full`. 색은 Material3가 `OnSurfaceVariant` 40%, 손잡이를 그리는 다른 시스템은 `Outline`이고, Fluent 2와 Breeze는 손잡이를 그리지 않습니다)는 시트 자신의 테두리 위, 위쪽 모서리의 클립 안에 그려지며, 밝은 테마와 어두운 테마 모두에서 시트 표면과 1.5:1 이상의 대비로 보입니다. `Sheet!`의 `handle` 인자(속성 214 `SheetHandle`, Bool, `Sheet`에만, 기본 참)로 끌 수 있습니다. 거짓이면 손잡이를 그리지 않고 끌기 동작은 그대로입니다.
- **손잡이 아래 간격.** 손잡이를 그리는 시트는 막대 위와 아래에 간격을 두고, 시트 내용은 손잡이 아래 그 간격 다음에서 시작합니다. Material3는 Compose `BottomSheetDefaults.DragHandle`과 같이 막대 위와 아래에 각각 22dp(`DragHandleVerticalPadding`)를 둡니다. 다른 디자인 시스템에서 손잡이 위와 아래 간격은 그 시스템의 시트 내용 여백, 곧 그 시스템의 `SheetStyle`이 이미 쓰는 `SpaceRole`입니다. 시스템마다 새 숫자를 만들지 않습니다. 손잡이 위 간격이 시트의 위쪽 여백을 대신하므로 둘이 겹쳐 쌓이지 않습니다. `handle(false)`이면 손잡이도 그 간격도 없고, 내용은 시트의 여백에서 바로 시작합니다. 이 간격 규칙은 아래 시트뿐 아니라 옆 가장자리에서 나오는 시트(side sheet)에도 똑같이 적용됩니다. 손잡이를 그리는 모든 시트에 손잡이 규칙은 하나입니다(`[leader, 2026-11-22]`). 와이어와 스키마는 바뀌지 않습니다. 할 일 샘플에서 시트의 제목이 손잡이 바로 밑에 붙어 보였고, 원인은 샘플이 아니라 손잡이 다음에 간격을 두지 않은 Renderer였습니다. 리더의 결정입니다(2026-11-21, 이슈 #914).
- **아래 안전 영역.** 아래 시트는 내용을 아래 안전 영역(19.9의 `bottom`)과 키보드 높이 중 큰 값만큼 띄웁니다. 시트 표면은 그대로 화면 아래 끝까지 닿고, 내용만 제스처 손잡이와 탐색 막대 위에서 끝납니다.
- **위 안전 영역.** 옆 가장자리에서 나오는 시트의 손잡이와 내용은 상태 표시줄 아래에서 시작하고, 높이를 정한 시트는 `max_height_fraction`이 1이어도 상태 표시줄 아래에서 멈춥니다([leader 승인] (darkpyonix leader, 2027-01-02)).

수용 기준:

1. Material3의 밝은 테마와 어두운 테마에서 손잡이 픽셀과 시트 표면의 대비가 1.5:1 이상입니다(fr21_sheet_handle_is_visible_in_both_themes).
2. `handle(false)`인 시트에는 손잡이가 없습니다(fr21_sheet_handle_can_be_hidden).
3. 아래 안전 영역이 있는 창에서 아래 시트의 마지막 행이 그 영역 위에서 끝납니다(fr21_bottom_sheet_clears_the_bottom_safe_area).
4. Android 기기(Galaxy Z Flip 4)에서 손잡이가 두 테마 모두 보이고 시트 내용이 제스처 손잡이에 닿지 않는 것을 화면으로 확인합니다. 사람 손으로 확인하는 항목입니다.
   - 확인(2026-11-20, Galaxy Z Flip 4 SM-F721N, 1080x2640, 밀도 3, develop, Material3): 손잡이와 시트 표면의 대비는 밝은 테마 1.98:1, 어두운 테마 2.69:1입니다. 시트 내용의 마지막 행은 y 2474에서 끝나고, 시스템의 아래 제스처 영역은 y 2544부터라서 내용이 그보다 23dp 위에서 끝납니다. 시트 표면은 화면 아래 끝까지 닿습니다. 캡처는 이슈 #843에 있습니다.
5. Material3 아래 시트에서 손잡이의 위 끝은 시트의 위 끝에서 22dp 아래에 있고, 첫 자식의 위 끝은 손잡이의 아래 끝에서 22dp 이상 아래에 있습니다(fr21_sheet_content_starts_below_the_handle).
6. Material3가 아니면서 손잡이를 그리는 디자인 시스템(GNOME)의 아래 시트에서 손잡이 아래 끝과 첫 자식 위 끝 사이의 간격이 그 시스템의 시트 내용 여백(시트의 왼쪽 끝에서 첫 자식까지의 거리)과 같습니다(fr21_sheet_handle_gap_is_the_sheet_padding_outside_material3).
7. `handle(false)`인 Material3 아래 시트에서 첫 자식은 시트의 위 끝에서 시트 내용 여백만큼 아래에서 시작하고, 손잡이 몫의 간격이 남지 않습니다(fr21_sheet_without_handle_leaves_no_gap).
8. 위 안전 영역이 50dp인 창에서 옆 시트의 손잡이는 그 아래에서 시스템의 간격만큼 떨어져 시작하고, `max_height_fraction(1.0)`인 시트의 위 끝은 50dp보다 위로 가지 않습니다(fr21_side_sheet_handle_has_its_room_below_the_status_bar, fr21_open_sheet_keeps_its_handle_below_the_status_bar).

#### 21.3.2 Esc가 열린 Dialog와 Sheet를 닫으려 합니다 (`Done`, 이슈 #476)

요청한 쪽: darkpyonix-ember(#502 감사). Esc로 시트가 닫히지 않고 닫기 버튼만 동작했습니다. 21.3.1은 가운데 시트의 Esc만 적었고, Dialog와 가장자리 시트는 적지 않았습니다. Rust API에는 `Key::Escape`도, 컨테이너의 `on_key_down`도 없어서 앱이 스스로 해결할 수 없으므로 Renderer가 합니다. 승인: 감독자 B(위임 권한).

- **모든 열린 `Dialog`와 `Sheet`(표현 방식과 상관없이)에서, Esc는 `OnDismiss`를 정확히 한 번 보냅니다.** 21.3의 "사용자가 닫으려 했다"는 사건과 같은 것입니다. 닫을지는 여전히 앱이 `Open`으로 정합니다. 그래서 저장하지 않은 변경을 묻는 확인 같은 앱의 보호 장치는 그대로 동작합니다.
- **열릴 때 Renderer가 키보드 포커스를 오버레이 안으로 옮깁니다.** 안에 포커스를 받을 컨트롤이 없어도 Esc가 오버레이에 닿습니다. 닫히면 포커스는 연 쪽으로 돌아갑니다(21.3.1의 포커스 규칙과 같습니다).
- **안쪽 컨트롤이 먼저입니다.** 포커스가 있는 컨트롤이 Esc를 쓰는 중이면(IME 조합 취소, 코드 편집기의 고스트 텍스트와 자동 완성 닫기) 그 컨트롤이 Esc를 받고 오버레이는 닫으려 하지 않습니다. 같은 키를 두 번 처리하지 않습니다.
- **겹쳐 열린 오버레이는 맨 위의 것만** `OnDismiss`를 받습니다.
- 새 속성, 새 키, 새 이벤트는 없고 와이어 변경도 없습니다.

수용 기준.
1. 열린 `Dialog`에 Esc를 보내면 `OnDismiss`가 한 번 가고, `Open`이 그대로이면 Dialog는 열려 있습니다(`fr21_escape_dismisses_an_open_dialog_once`).
2. `Presentation=Edge`와 `Centered`의 열린 `Sheet` 각각에서 같습니다(`fr21_escape_dismisses_an_open_sheet_once`).
3. 안에 포커스를 받을 컨트롤이 없는 오버레이도 열린 직후의 Esc로 닫으려 합니다(`fr21_escape_reaches_an_overlay_with_no_focusable_content`).
4. 포커스된 `TextField`가 IME 조합 중이면 Esc는 조합을 취소하고 `OnDismiss`는 가지 않습니다(`fr21_escape_in_a_composing_text_field_does_not_dismiss`).
5. 시트 위에 열린 `Dialog`에서 Esc는 `Dialog`의 `OnDismiss`만 한 번 보내고 시트의 것은 보내지 않습니다(`fr21_escape_goes_to_the_topmost_overlay`).
6. 닫히면 포커스가 오버레이를 연 컨트롤로 돌아갑니다(`fr21_escape_returns_focus_to_the_opener`).

**Android의 뒤로 가기**(이슈 #559). Android의 뒤로 가기(시스템 Back 제스처와 버튼)는 Escape와 같은 규칙을 따릅니다. 맨 위의 열린 `Dialog`, `Sheet`, `Popover` 하나에 `OnDismiss`를 한 번 보내고, `Open`은 Host가 바꿉니다. 열린 오버레이가 없으면 Back은 지금처럼 앱(또는 탐색)에 갑니다. IME 조합 중이면 먼저 조합을 끝내는 것도 Escape와 같습니다.

- 열린 Sheet 위에 Dialog가 있을 때 Back 한 번은 Dialog에만 `OnDismiss`를 보내고, 두 번째 Back은 Sheet에 보냅니다(fr21_android_back_dismisses_the_topmost_overlay_once).
- 열린 오버레이가 없으면 Back이 소비되지 않습니다(fr21_android_back_without_overlay_passes_through).

#### 21.3.4 시트의 멈춤 높이와 끌어서 닫기 (`Done`, 이슈 #309, [leader, 2026-11-22])

휴대폰 폭의 동작 시트와 거르기 시트는 화면 절반에서 멈췄다가 끌어 올리면 거의 전체로 펴집니다(iOS의 medium·large detent, Material의 partially expanded·expanded). 지금의 가장자리 시트는 한 높이뿐이고, 끌어서 닫기는 늘 켜져 있습니다.

- **새 속성 `SheetDetents`**(속성 태그 224, u32 비트 집합): `Medium = 1`, `Large = 2`. 둘 다 켜면 시트는 `Medium`에서 열리고, 사용자가 끌어 올리면 `Large`로, 내리면 `Medium`으로 돌아갑니다. 하나만 켜면 그 높이 하나입니다. 보내지 않으면(0) 지금처럼 디자인 시스템이 정한 한 높이입니다. 모르는 비트는 `ProtocolError`입니다.
- `Medium`은 창 높이의 절반, `Large`는 창 높이에서 위쪽 안전 영역과 디자인 시스템의 위쪽 여백을 뺀 높이입니다. 정확한 여백은 `ComponentRules`의 답입니다(FR-14.1).
- **지금 어느 높이에 있는지는 Renderer의 상태입니다(D5).** 끄는 동안과 멈춘 뒤에도 경계를 넘는 것은 없습니다. 21.3의 "끌기는 경계를 넘지 않는다"와 같습니다.
- **새 속성 `SheetDragToDismiss`**(속성 태그 225, Bool). 기본값은 참이고 지금의 동작입니다. 거짓이면 아래로 끌어도 가장 낮은 멈춤 높이에서 멈추고 `OnDismiss`를 보내지 않습니다. Esc, Android Back, 바깥 누르기의 `OnDismiss`(21.3, 21.3.2)는 이 값과 상관없이 그대로입니다. 저장하지 않은 입력이 있는 시트를 실수로 끌어 닫지 않게 하는 값이고, 닫는 다른 길까지 막는 값이 아닙니다.
- `Presentation=Centered`(21.3.1)와 데스크톱의 옆 시트에는 멈춤 높이가 없습니다. 두 속성은 그 표현에서 무시되고 오류가 아닙니다. 같은 선언이 창 폭에 따라 표현을 바꾸기 때문입니다.
- **Rust API**: `Sheet!`의 `detents: SheetDetents`(`SheetDetents::MEDIUM | SheetDetents::LARGE`)와 `drag_to_dismiss: bool` 매개변수. 보내지 않으면 속성을 쓰지 않습니다.

수용 기준:

1. 두 속성이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다. 모르는 비트는 `ProtocolError`입니다(`fr21_3_4_sheet_detents_round_trip`).
2. `Medium | Large`인 가장자리 시트가 창 높이의 절반으로 열리고, 위로 끌면 `Large` 높이에서 멈추며, 다시 내리면 `Medium`에서 멈춥니다. 그동안 Host는 아무 사건도 받지 않습니다(렌더러 테스트, `fr21_3_4_a_sheet_rests_at_its_detents`).
3. `drag_to_dismiss = false`인 시트는 끝까지 끌어도 `OnDismiss`를 보내지 않고, Esc는 여전히 한 번 보냅니다(`fr21_3_4_drag_to_dismiss_off_keeps_the_sheet`).
4. 두 속성을 보내지 않은 시트의 그림과 동작은 이 변경 전과 같습니다(기존 시트 테스트가 그대로 통과).

#### 21.4 일시 메시지는 노드가 아닙니다

Snackbar를 위젯 태그로 만들면 Host가 **자기 소멸 타이머를 모델링해야 합니다.** "지금부터 4초 동안 열림"이라는 상태를 Rust가 들고, 4초 뒤에 워커가 신호를 보내 프레임을 돌려서 노드를 지워야 합니다. 4초짜리 애니메이션을 위해 VirtualDom이 도는 셈이고, D5가 스크롤 위치와 IME 조합을 Renderer에 둔 것과 정확히 같은 이유로 틀렸습니다.

메시지는 **수명을 가진 사건**이지 트리의 일부가 아닙니다. 그래서 새 **Mutation 태그 12 `ShowMessage`** 하나를 더합니다. Host는 "이 말을 전하라"고 한 번 말하고 잊습니다.

```
tag 12, 44바이트: handler_id: u64, text: (offset, len), action: (offset, len), duration: u16, vertical: u16, horizontal: u16, reserved: u16, offset_dp: f32, window_id: u32
```

처음 정한 레코드는 32바이트였습니다. 일시 메시지의 자리와 거리(이슈 #577, 아래)가 PR #721(`5802be7e`)로 `vertical`, `horizontal`, `offset_dp`를 더해 40바이트가 되었습니다([leader, 2026-11-21]). 메시지가 뜨는 창(FR-53.4.1, 이슈 #1129)이 끝에 `window_id`를 더해 44바이트가 되었습니다([leader, 2026-11-30]). `vertical`과 `horizontal`이 0이면 디자인 시스템이 정한 자리이고, 둘은 함께 0이거나 함께 0이 아닙니다. `offset_dp`가 NaN이면 거리를 정하지 않은 것입니다.

- `handler_id`는 동작 라벨을 눌렀을 때 보낼 핸들러 id입니다. 동작이 없으면 0이고, 그때 `action`은 빈 문자열입니다. 누르면 기존 `Clicked`(이벤트 태그 1)를 `node_id = 0`으로 보냅니다. 메시지에는 노드가 없기 때문입니다.
- `duration`은 `Short=1`, `Long=2`인 닫힌 열거형입니다. 실제 밀리초는 디자인 시스템이 정합니다. 반드시 확인을 받아야 하는 메시지는 일시 메시지가 아니라 `Dialog`이므로 "무기한"은 두지 않습니다.
- **연달아 온 메시지는 줄을 섭니다.** 한 번에 하나만 보이고, 보이는 것이 수명을 다하면 다음 것이 나타납니다. 나중 것이 앞의 것을 지우면 사용자가 방금 한 일에 대한 응답을 못 보게 되고, 둘을 겹쳐 쌓으면 화면이 가려집니다. 줄은 유한하며(8개) 넘치면 **가장 오래 기다린 것부터 버립니다.** 밀려 버려지는 쪽이 이미 사용자가 잊은 조작에 대한 응답이기 때문입니다.
- 큐도, 스레드 홉도 아닙니다. `ShowMessage`는 다른 모든 레코드와 같은 배치를 타고 같은 호출 안에서 적용됩니다(PR-1).

#### 21.5 와이어 추가분

위젯 태그(FR-15.2의 29 뒤에 덧붙입니다):

| 태그 | 위젯 | 여섯 시스템 대응 |
|---|---|---|
| 30 | `Navigation` | 21.1의 표. 표현은 Renderer가 고릅니다 |
| 31 | `NavigationItem` | 목적지 하나. 라벨과 아이콘을 속성으로 싣습니다 |
| 32 | `Sheet` | 가장자리에서 들어오는 임시 표면 |

속성 태그: 위젯 태그 30-32의 블록은 **60-69**입니다(FR-15.2.2의 다음 블록).

| 태그 | 속성 | 값 |
|---|---|---|
| 60 | `Icon` | `IconRole` 태그(u32). 0은 "보내지 않음" |

나머지는 전부 기존 태그를 씁니다. `Navigation`은 `SelectedIndex`(42), `NavigationItem`은 `Text`(1), `Enabled`(3), `OnClick`(5), `Sheet`는 `Open`(40)과 `OnDismiss`(41)입니다.

`IconRole`에 탐색이 필요로 하는 의미 셋을 덧붙입니다: `Home=9`, `List=10`, `Inbox=11`. 기존 8개와 같은 규칙으로, Host는 의미만 보내고 그림은 Renderer가 시스템별로 그립니다.

#### 21.2.2 목적지 옆에 있어야 하는 것들 (`Agreed`)

참조의 사이드바는 목적지 목록만이 아닙니다. 머리에 애플리케이션의 마크와 이름이 있고, 목적지들이 이름 붙은 묶음으로 나뉘어 있으며, 발치에 계정 줄이 있습니다. 21.2가 정한 것은 목적지들뿐이라 나머지 셋은 말할 방법이 없었고, 샘플은 그래서 사이드바에 목적지 두 개만 있는 화면을 그리고 있었습니다.

**새 위젯은 만들지 않습니다.** 셋 다 이미 있는 어휘로 말합니다.

- **머리와 발치는 `ScaffoldSlot`입니다.** `Navigation`의 자식 중 `Slot`(태그 61)이 `TopBar`인 것은 목적지들 **위**에, `BottomBar`인 것은 **아래**에 놓입니다. 슬롯은 "내 부모 안에서 내가 어디에 놓이는지"를 말하는 것이고, 그 뜻은 Scaffold 안에서나 Navigation 안에서나 같습니다. 새 위젯 태그도 새 속성 태그도 필요 없습니다.
- **묶음은 `NavigationItem`의 속성 하나입니다.** `Section`(추가 전용 태그 **76**)은 문자열이고. 67에서 74는 18.1.1이 제스처로, 75는 FR-30이 `ButtonKind`로 이미 예약했으므로 그 뒤의 첫 자리입니다, 같은 문자열을 든 이웃한 목적지들이 한 묶음이 되며 그 문자열이 묶음의 머리글이 됩니다. 속성을 보내지 않은 목적지는 어느 묶음에도 속하지 않고 지금처럼 그려집니다.
- **무엇으로 그려지는지는 디자인 시스템이 답합니다**(FR-14.1). 머리글의 크기와 색, 접히는지 여부, 슬롯이 스크롤을 따라 움직이는지는 `ComponentRules`의 답이지 Host의 속성이 아닙니다.

**막대에서는 슬롯도 묶음도 그려지지 않습니다.** 하단 막대는 목적지 다섯 개가 나란히 선 줄이고, 거기에 머리글이나 워드마크가 들어갈 자리는 없습니다. 좁은 창에서 사라지는 것은 목적지가 아니라 그 둘입니다.

수용 기준:

1. 서랍으로 그려진 `Navigation`에서 `TopBar` 슬롯의 내용이 첫 목적지 위에, `BottomBar` 슬롯의 내용이 마지막 목적지 아래에 나타납니다.
2. 같은 `Section`을 든 이웃한 목적지들 위에 그 문자열이 머리글로 한 번 나타나고, 문자열이 바뀌면 새 머리글이 납니다.
3. 막대로 그려진 같은 선언에는 슬롯도 머리글도 나타나지 않고, 목적지들만 나란히 섭니다.
4. 속성을 보내지 않은 목적지의 그림은 이 변경 전과 같습니다.

#### 21.2.4 목적지의 개수 (`Agreed`, 이슈 #631, [leader, 2026-11-22])

할 일 참조는 서랍의 목적지마다 옆에 개수를 둡니다(My Day 4, All 14 등). 채팅과 메모장 참조도 행에 개수나 배지를 둡니다. 그런데 `NavigationItem`에는 개수를 말할 방법이 없어서, 앱이 목적지 목록을 직접 그리는 좁은 화면에는 개수가 있고 디자인 시스템의 레일과 서랍에는 없었습니다. 같은 목적지가 폭에 따라 개수를 잃습니다.

- **새 태그는 없습니다.** `Badge`의 `Count`(속성 태그 80, 정수)를 `NavigationItem`도 받습니다. 뜻은 같습니다. 보내지 않은 것은 개수가 없는 것이고, 0은 "0개"입니다. 스키마 해시는 움직이지 않습니다(위젯마다 받는 속성은 렌더러의 표이고 스키마가 아닙니다).
- **Rust API**: `NavigationItem!`의 `count: u32` 매개변수(생략하면 보내지 않음).
- **어디에 그려지는지는 디자인 시스템이 답합니다**(FR-14.1). 서랍과 사이드바에서는 그 플랫폼이 사이드바 행의 뒤쪽 개수를 두는 자리(행 끝의 보조 글자색 숫자)에, 막대와 레일에서는 목적지 아이콘 위의 배지(`Badge`의 `ComponentRules.badge()`와 같은 모양과 줄임 규칙)로 그립니다. 선택된 행에서는 선택 표시 위에서 읽히는 색입니다.

수용 기준:

1. 서랍으로 그려진 `Navigation`에서 `count`가 4인 목적지의 행 끝에 "4"가 그려지고, `count`를 보내지 않은 목적지에는 아무것도 그려지지 않습니다. 일곱 디자인 시스템 모두입니다(`fr21_2_4_drawer_destination_draws_its_count`).
2. 막대와 레일로 그려진 같은 선언에서 그 목적지의 아이콘에 배지가 붙고, 그 글자는 같은 디자인 시스템의 `Badge`가 같은 개수로 보이는 글자와 같습니다(`fr21_2_4_bar_and_rail_destination_badges_its_count`).
3. `count`가 바뀌면 그 목적지만 다시 그려지고, 다른 목적지는 다시 구성되지 않습니다.
4. 할 일 샘플의 서랍 목적지가 개수를 싣고, 좁은 화면의 목적지 목록과 같은 숫자를 보입니다.

#### 21.2.3 애플리케이션이 고르는 Compact 표현 (`Agreed`, 이슈 #526) 소유자의 위임을 받은 리더의 결정입니다.

**21.2의 대응은 그대로 툴킷의 기본입니다.** 아무것도 고르지 않은 애플리케이션의 Compact 창은 디자인 시스템이 막대를 두는 곳에서 하단 막대를 받고, Cupertino와 Liquid Glass의 데스크톱에서는 21.2.1의 치워둠을 받습니다.

그런데 같은 좁은 창이라도 애플리케이션마다 참조가 다릅니다. 세로 Gemini 참조는 Android에서도 하단 막대가 없고, 왼쪽 위의 토글이 사이드바를 엽니다. 할 일 참조에는 목적지를 부르는 막대도 토글도 없습니다(FR-22.1). 디자인 시스템의 규칙은 플랫폼을 따르고 애플리케이션을 모르므로 이 차이에 답할 수 없습니다. 그래서 Compact의 표현 하나만은 애플리케이션이 명시적으로 고를 수 있습니다.

- **Rust API**: `Navigation(selected).compact(CompactNavigation::Sidebar)`. 값은 셋입니다.
  - `CompactNavigation::Default`(와이어 0): 디자인 시스템의 답입니다(21.2, 21.2.1). 고르지 않은 것과 같고 속성을 보내지 않습니다.
  - `CompactNavigation::Sidebar`(1): 토글 뒤로 치워진 사이드바입니다(21.2.1의 치워둠). 일곱 디자인 시스템 전부에서 같은 뜻이고, 나와 있을 때의 모양(폭, 색, 선택 표시)은 그 디자인 시스템의 서랍과 같습니다.
  - `CompactNavigation::None`(2): Compact에서 목적지가 화면에 없고 부르는 버튼도 없습니다. 목적지로 가는 길은 애플리케이션이 직접 그립니다(FR-22.3의 6번). 이름은 Compose의 `NavigationSuiteType.None`을 따릅니다.
  - `CompactNavigation::Floating`(3, 이슈 #311, `Done`, [leader, 2026-11-22]): Compact에서 목적지들이 창 아래쪽에 떠 있는 알약 모양의 막대가 됩니다. 페이지는 막대 밑까지 이어지고 막대 뒤로 비칩니다. 막대는 아래쪽 안전 영역과 디자인 시스템의 여백만큼 창 가장자리에서 떨어지고, 바탕은 23.3.1의 `Backdrop`과 같은 길로 그 디자인 시스템이 정한 흐림과 색입니다(Liquid Glass와 Cupertino는 유리, 나머지는 그 시스템의 떠 있는 표면). 페이지의 스크롤 컨테이너는 마지막 내용이 막대에 가리지 않도록 막대 높이만큼 아래 여백을 받습니다. 앱이 안전 영역을 직접 읽어야 하는 경우는 `window_size().safe_area`가 위·아래·양옆을 모두 줍니다. 모바일의 위쪽 값도 Compose의 `safeDrawing`에서 오므로 따로 읽을 길을 더하지 않습니다.
- **고르는 것은 Compact 하나입니다.** Medium과 Expanded의 레일과 서랍은 21.2 그대로 디자인 시스템이 답합니다. 앱은 크기 클래스를 읽지 않고(FR-22) 값을 한 번 보내며, 그 값이 어느 폭에서 쓰이는지는 Renderer가 정합니다.
- **와이어**: 새 속성 `CompactNavigation`(추가 전용 태그 **185**, u32)을 `Navigation`에만 싣습니다. 값은 새 역할 열거형 `CompactNavigation`(`Sidebar = 1`, `None = 2`)의 태그이고, 0은 보내지 않은 것과 같습니다. 스키마 해시가 움직입니다. 21.2.1의 "와이어에 새로 실리는 것이 없습니다"는 기본에 대해 여전히 참입니다.
- **사이드바가 나와 있는지는 여전히 Renderer의 상태입니다(D5).** 21.2.1과 같이, 사용자가 토글을 여닫는 동안 경계를 넘는 것은 없습니다.
- **토글은 페이지 내용 위에 그려지지 않습니다.** 치워둠의 토글은 자기 자리를 가집니다. 창 캡션이 있고 페이지가 막대로 시작하면 그 막대의 내용이 창 버튼과 토글 뒤에서 시작하고(FR-19.2의 같은 줄), 그렇지 않으면 페이지가 토글의 줄 아래에서 시작합니다. 앱이 고른 치워둠과 디자인 시스템이 고른 치워둠에 똑같이 적용됩니다. 이슈 #526에서 macOS와 웹의 420폭 academic, social, todo, selfcare가 토글을 페이지 제목 위에 그렸습니다.

수용 기준:

1. `Sidebar`를 고른 `Navigation`은 일곱 디자인 시스템 전부에서 Compact 창에 하단 막대 없이 토글 하나를 그리고, 토글을 누르면 목적지들이 페이지 위로 나옵니다(`fr21_2_3_a_chosen_sidebar_is_put_away_on_every_design_system`).
2. `None`을 고른 `Navigation`은 일곱 디자인 시스템 전부에서 Compact 창에 목적지도 토글도 그리지 않고, 페이지가 창 전체를 씁니다(`fr21_2_3_a_chosen_none_draws_no_destinations_on_every_design_system`).
3. 고른 값은 Medium과 Expanded의 표현을 바꾸지 않습니다(`fr21_2_3_the_choice_leaves_medium_and_expanded_to_the_design_system`).
4. 치워둠의 토글은 페이지 내용과 겹치지 않습니다. `Navigation`이 페이지를 직접 들 때와 `Scaffold`의 하단 슬롯에 있을 때, 페이지가 막대로 시작할 때와 그렇지 않을 때, 그 넷 모두에서 일곱 디자인 시스템 전부의 토글 경계가 페이지 첫 내용의 경계와 겹치지 않습니다(`fr21_2_3_the_toggle_never_overlaps_the_page`). 창 캡션이 있을 때 막대의 내용이 토글 뒤에서 시작하는 것도 확인합니다(`fr21_2_3_a_bar_on_the_caption_starts_after_the_toggle`).
5. 값을 고르지 않은 `Navigation`은 이 변경 전과 같은 표현으로 그려집니다(`fr21_2_3_without_a_choice_the_design_system_answers_as_before`).
6. Rust API가 `Sidebar`와 `None`을 태그 185의 1과 2로 쓰고, 고르지 않으면 이 속성을 보내지 않습니다(`fr21_2_3_compact_navigation_writes_its_tag`).
7. `Floating`을 고른 `Navigation`은 일곱 디자인 시스템 전부에서 Compact 창에 떠 있는 막대 하나를 그리고, 막대의 아래 경계가 창 아래 경계에서 아래쪽 안전 영역 이상 떨어지며, 페이지가 막대 밑까지 이어집니다. Medium과 Expanded는 바뀌지 않습니다(`fr21_2_3_a_chosen_floating_bar_floats_on_every_design_system`).
8. `Floating` 막대 밑의 `ScrollColumn`을 끝까지 내리면 마지막 자식의 아래 경계가 막대의 위 경계보다 위에 있습니다(`fr21_2_3_the_floating_bar_never_hides_the_last_item`).
9. 위쪽 안전 영역이 있는 창(테스트에서 주입한 inset)에서 `window_size().safe_area.top`이 그 값입니다(`fr21_2_3_safe_area_top_is_reported`).

#### 21.5.1 참조 화면이 요구하는 의미들 (`Agreed`)

클론 코딩한 샘플들을 참조와 나란히 놓자 어휘에 없어서 그릴 수 없는 것이 여덟 개 나왔습니다. `Menu=12`, `History=13` 뒤에 이어 붙입니다.

| 태그 | 의미 | 어디에 쓰이는가 |
|---|---|---|
| 14 | `Send` | 컴포저가 지금 쓴 것을 보냅니다. 위를 가리키는 화살표입니다 |
| 15 | `Mic` | 말로 넣습니다 |
| 16 | `Image` | 그림 |
| 17 | `Video` | 영상 |
| 18 | `Library` | 모아 둔 것 |
| 19 | `Sidebar` | 옆의 목적지들을 치우거나 꺼냅니다(21.2.1) |
| 20 | `Compose` | 새로 씁니다. 펜입니다 |
| 21 | `Collapse` | 접힌 것을 펴거나 접습니다. 아래를 가리키는 꺾쇠입니다 |

- **여덟 개 다 뜻이고 그림이 아닙니다**(16.2). `Send`는 "보낸다"이지 "위 화살표"가 아니며, 어느 시스템이 종이비행기로 그려도 규칙은 그대로입니다.
- **없는 것을 가까운 것으로 대신 쓰지 않습니다.** `Send` 자리에 `Forward`를 놓으면 화살표가 옆을 가리키고, 그것은 다음으로 넘어간다는 뜻이지 보낸다는 뜻이 아닙니다. 어휘에 없는 의미는 대신 쓰는 것이 아니라 더하는 것입니다.
- 기존 태그는 움직이지 않습니다. 추가 전용입니다.

#### 21.6 디자인 시스템은 하나씩 늘어나야 합니다

세 부류 모두 `ComponentRules`에 답을 하나씩 더합니다: `navigation(WindowSizeClass)`, `sheet(WindowSizeClass)`, `message()`.

**셋 다 기본 구현을 가집니다.** 기본값은 그 시스템의 토큰 표(색, 모서리, 간격)에서 유도되므로, 아무것도 재정의하지 않은 시스템도 남의 색이 아니라 자기 색으로 나옵니다. 재정의하지 않으면 안 되는 것은 없고, 시스템은 의견이 있는 것만 답합니다. 일곱 번째 디자인 시스템이 들어올 때 이 세 멤버 때문에 컴파일이 깨지지 않는 것이 요점입니다(FR-14.2).

#### 21.7 수용 기준

1. 같은 `Navigation` 선언이 폭 500dp에서 하단 막대로, 700dp에서 레일로, 1100dp에서 서랍으로 그려집니다. 세 폭의 스크린샷으로 확인합니다.
2. 창을 넓혀 표현이 바뀌는 동안 `Navigation`의 자식 노드가 새로 만들어지지 않습니다(`Create` 레코드가 나오지 않습니다).
3. 목적지를 고르면 그 목적지의 `OnClick` 핸들러로 `Clicked` 이벤트가 **정확히 한 번** 갑니다. 선택 표시는 Host 배치 없이 바뀝니다.
4. `Sheet`를 끌어 닫으면 `OnDismiss`가 한 번 가고, 끄는 동안에는 아무 이벤트도 가지 않습니다.
5. `ShowMessage` 두 개가 한 배치에 오면 첫 번째만 보이고, 그 수명이 끝난 뒤에 두 번째가 보입니다.
6. 메시지의 동작 라벨을 누르면 `node_id = 0`으로 `Clicked`가 갑니다.
7. 44바이트 `ShowMessage` 레코드(#577의 자리와 거리 칸, FR-53.4.1의 `window_id`를 포함, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))가 Rust와 Kotlin 양쪽에서 같은 바이트로 인코딩되고 디코딩됩니다(PR-4 벡터).
8. 세 위젯이 여섯 디자인 시스템 전부에서 렌더링되고, 새 디자인 시스템은 `ComponentRules` 구현 하나로 끝납니다.

#### 21.8 지금까지 확인된 것

1번부터 7번까지 통과했습니다. 1번은 `fr21_one_declaration_is_a_bar_a_rail_and_a_drawer`가 500dp/700dp/1100dp에서 막대/레일/서랍의 치수를 재고, 같은 폭에서 찍은 스크린샷 아홉 장(디자인 시스템 3 × 폭 3)을 눈으로 확인했습니다. 2번은 `fr21_navigation_is_one_declaration_and_a_resize_creates_nothing`(지금 dioxus-compose의 `tests/navigation_sheets_messages.rs`에 있음), 3번은 Host와 Renderer 양쪽, 4번은 `fr21_dragging_a_sheet_shut_reports_one_dismissal_and_nothing_during_the_drag`, 5번은 `fr21_two_messages_in_one_batch_are_shown_one_at_a_time_in_order`, 6번은 양쪽, 7번은 갱신된 `mutations.bin` 벡터와 `fr21_the_message_record_in_the_vector_decodes_to_the_same_values`입니다.

**8번은 아직입니다.** Renderer의 `ComponentRules` 구현은 현재 셋(Material 3, Cupertino, Fluent)이고, GNOME/Breeze/Deepin은 다른 작업에서 들어오는 중입니다. 세 멤버 전부 토큰 표에서 유도한 기본 구현을 가지므로 그 셋이 합류할 때 컴파일이 깨지지 않고 각자의 색으로 나오지만, "여섯 시스템 전부"는 그 작업이 합쳐진 뒤에 확인해야 합니다. 그때까지 이 요구사항은 `Done`이 아닙니다.

**시트의 최대 높이**(이슈 #445). `Sheet`에 `max_height_fraction(f32)`(창 높이에 대한 비율, 0보다 크고 1 이하)이 있습니다. 내용이 작으면 시트는 내용 높이이고, 크면 그 비율에서 멈추고 안이 스크롤됩니다. Ember 목업은 0.85입니다. 속성 하나를 보내고, 부르지 않으면 지금과 같습니다. 수용 기준: 창 높이 800dp에서 `max_height_fraction(0.85)`인 시트에 1000dp 내용을 넣으면 시트 높이가 680dp이고 내용이 스크롤되며, 200dp 내용이면 시트 높이가 내용 높이입니다(fr21_sheet_max_height_fraction).

**일시 메시지의 자리**(이슈 #577). `Message::with_placement(MessagePlacement { vertical: Top | Bottom, horizontal: Start | Center | End })`와 `with_offset(dp)`(가장자리에서 떨어지는 거리)가 있습니다. 기본은 지금과 같은 디자인 시스템의 자리입니다. 안전 영역과 앱의 막대(하단 탭 막대, 상단 막대)를 피합니다. `ShowMessage` 레코드에 칸이 더해져 스키마 해시가 움직입니다. 수용 기준: `Bottom`과 `Center`에 offset 96인 메시지가 아래쪽 안전 영역에서 96dp 위, 가로 가운데에 그려지고(fr21_message_placement_bottom_center), `Top`과 `End`가 오른쪽 위에 그려집니다(fr21_message_placement_top_end). 지정하지 않은 메시지는 지금과 같은 자리입니다.

### FR-22 샘플 애플리케이션의 참조 구현 (`Agreed`)

#### 22.6 데스크톱 샘플 배포 번들 (`Draft`)

샘플 릴리스는 각 데스크톱 대상에 설치하거나 바로 실행할 수 있는 플랫폼 형식을 제공합니다. macOS arm64는 실행 가능한 `.app`과 전달용 `.dmg`, Windows x64는 압축을 푼 자리에서 실행되는 `.zip`과 `.msix`, Linux x64와 arm64는 `.AppImage`를 만듭니다. 이름, 번들 식별자, 설명은 각 샘플의 `Dioxus.toml`에서 읽고 아이콘과 플랫폼 메타데이터에 사용합니다.

**2026-10-05: 배포 형식은 Compose 플러그인의 형식 표와 같습니다.** compose-rust는 별도 표를 두지 않고 Compose 플러그인과 같은 표를 따릅니다. 형식의 템플릿과 메타데이터는 core-extended의 `extended/packaging/`에서 가져오며 커밋으로 고정합니다. 이 절의 수용 기준이 판단의 기준입니다.

**2026-10-05: 앱 밖에서 하는 직접 배포는 세 OS 모두 Velopack으로 패키징하고 갱신합니다.** `vpk`는 CI 러너에만 설치합니다. 스토어 패키지와 배포판 패키지는 Velopack 밖에서 따로 만듭니다.

| OS | 앱 | 직접 배포 패키지 (Velopack) | 따로 만드는 패키지 |
|---|---|---|---|
| macOS | `.app` | `.dmg` (vpk의 portable `.zip` 안의 `.app`으로 만듦) | 스토어 `.pkg` |
| Linux | `.AppImage` (vpk의 자체 갱신 AppImage) | 같음 | `.deb`, `.rpm`, Flatpak |
| Windows | `.exe` | `Setup.exe`, `.msi` (`vpk pack --msi`) | 스토어 `.msix` |

- Windows: 설치 `.exe`는 vpk의 `Setup.exe`입니다. NSIS나 WiX를 직접 다루지 않습니다. `.msi`는 `vpk pack --msi`로 만들며(Velopack이 자체 WiX 포크를 묶어 둡니다) 더 이상 결정 중이 아닙니다. 설치 위치는 `PerUser`가 기본이고 `PerMachine`은 선택입니다. 갱신은 두 설치 방식 모두 `Update.exe`가 맡습니다. `.msix`는 스토어용으로 따로 만듭니다.
- macOS: Velopack은 `.dmg`를 만들지 않으므로, 우리의 dmg 단계가 vpk의 portable `.zip` 안의 `.app`으로 `.dmg`를 만듭니다. Sparkle은 쓰지 않고, Velopack이 `.app`을 갱신합니다. Mac App Store용 `.pkg`는 따로 만듭니다(vpk의 `.pkg`는 일반 설치 프로그램입니다).
- Linux: `.AppImage`는 vpk의 자체 갱신 AppImage이며 zsync는 쓰지 않습니다. `.deb`, `.rpm`, Flatpak은 따로 만듭니다.
- Mac App Store용 `.pkg`는 2026-10-03에 범위 밖으로 두었으나(이슈 #4) 이제 범위 안입니다.
- **범위 밖: 앱 안의 업데이트 SDK나 래퍼.** 앱 개발자는 Velopack SDK를 직접 씁니다. 우리가 만드는 것은 패키지와 갱신 피드(nupkg 전체와 델타, `releases.{channel}.json`)입니다.
- 기존 규칙은 그대로입니다. 번들은 실행 파일 하나와 아이콘, 메타데이터만 담고, 체크섬을 기록하며, MSIX는 서명하지 않은 채 설치 안내와 함께 냅니다.

> 윈도우는 Velopack으로 하자. NSIS랑 wix는 너무 별로야.
>
> 업스트림이 지원하는게 저렇게 다양하면 업스트림쪽에서 확장하는게 맞긴 하지. Mac: 앱은 .app 패키지는 .dmg 스토어 패키지는 .pkg / 리눅스: 앱 .appimage 패키지는 .deb/.rpm 스토어 패키지는 .flatpack / 윈도우: 앱 .exe 패키지는 .msi/.exe(설치) 스토어 패키지는 .msix
>
> 업데이트 sdk 때문에 그런거면 그건 우리가 커버쳐줄 부분은 아닌거같아.
>
> (소유자, 2026-10-05)

**2026-10-03(INTENT D17, NFR-15): 번들이 담는 것은 실행 파일 하나입니다.** 렌더러와 Skia와 ICU 데이터가 실행 파일 안에 있으므로, 아래 문단의 라이브러리 배치는 GraalVM native-image 경로의 기록이고 1.0.0의 번들에는 해당하지 않습니다.

렌더러 라이브러리와 동반 파일은 각 번들 안에 그대로 들어갑니다. macOS는 렌더러의 `lib` 디렉터리 전체를 `Contents/Frameworks/lib`에 두며 실행 파일의 참조를 상대 경로로 바꿉니다. Windows는 DLL을 실행 파일 옆에 두고 렌더러의 `lib` 디렉터리를 보존합니다. Linux는 실행 파일 옆 `lib` 디렉터리를 두고 `DT_NEEDED`와 rpath를 상대 경로로 바꿉니다. 라이브러리 파일 자체를 압축하지 않습니다.

수용 기준:

1. 네 데스크톱 릴리스 행은 각 샘플에 해당 플랫폼 형식의 아티팩트를 만들고 체크섬을 기록합니다.
2. 각 번들의 실행 파일은 빌드 머신의 렌더러 절대 경로를 참조하지 않으며, 번들 안에 렌더러와 동반 파일이 있습니다.
3. 번들의 이름, 식별자, 설명은 샘플 설정과 일치하고 아이콘이 포함됩니다. 잘못된 입력은 어떤 파일도 쓰기 전에 거부하고, 빠진 스토어 사실(`[linux.store] license`, `homepage`, `[bundle] identifier`, `--exec`, `--version` 등)은 설정해야 할 키 이름을 알려 줍니다(fr22_6_3_bad_values_are_refused_before_any_file_is_written, fr22_6_3_missing_store_facts_name_the_key_to_set). Velopack이 만드는 직접 배포 패키지에서는 vpk가 쓰는 자리가 있습니다. Linux `.AppImage`의 desktop 항목 `Comment`는 vpk가 제목과 버전으로 쓰므로, 그 형식에서는 이름(`Name`)과 아이콘(`Icon`)을 확인하고 설명은 같은 샘플의 `.deb`, `.rpm`, Flatpak의 메타데이터로 확인합니다. `Setup.exe`와 `.msi`는 내용물 대신 형식(Windows 실행 파일, Windows Installer 데이터베이스)을 확인하고, 그 안에 들어가는 앱은 전체 `.nupkg`의 `.nuspec`(id, 제목, 버전, 주 실행 파일, 채널)과 `lib/app/`의 실행 파일로 확인합니다. 샘플마다 Velopack 채널은 `<sample>-<target>`이어서, 한 릴리스에 모든 샘플과 대상의 갱신 피드(`releases.<sample>-<target>.json`)가 겹치지 않고 함께 놓입니다. 스토어 `.pkg`의 앱에는 Velopack 갱신기가 없습니다(스토어가 갱신합니다).
4. MSIX는 서명되지 않은 패키지로 생성됩니다. 설치에는 개발자 모드 또는 신뢰된 인증서로 다시 서명하는 절차가 필요함을 릴리스에 알립니다. 실제 설치 확인은 Windows 환경에서 수동으로 합니다.
5. 위 표의 형식마다 아티팩트를 만들고 체크섬을 기록합니다. 형식이 `.dmg`, `.pkg`, `.deb`, `.rpm`, `Setup.exe`, `.msi`, Flatpak 중 무엇이든 번들은 애플리케이션의 프로그램과 아이콘, 메타데이터만 담습니다. 샘플은 프로그램이 하나입니다. 프로그램이 여럿인 애플리케이션은 한 폴더에 모아 `packager-linux`에 넘깁니다(`--payload`). `.deb`와 `.rpm`은 그 폴더 바로 아래의 프로그램을 모두 `/usr/bin`에 설치합니다. 설치하지 않을 것(폴더, 실행 권한이 없는 파일, 공유 라이브러리)이 있으면 그 이름을 알리고, 어떤 파일도 쓰기 전에 거부합니다. 애플리케이션이 시작하는 프로그램이 패키지에서 조용히 빠지지 않게 하기 위해서입니다. [leader 승인] (darkpyonix leader, 2026-12-27, #1320) (fr22_6_5_deb_and_rpm_install_every_program_of_the_payload, fr22_6_5_deb_and_rpm_refuse_what_they_would_leave_out). CI가 아티팩트의 존재와 내용물 목록, 체크섬 기록을 검사합니다.
6. `.deb`와 `.rpm`은 각각 `dpkg-deb --info`와 `rpm -qp --info`로 이름, 버전, 설명이 샘플 설정과 일치하는지 CI에서 확인합니다. 두 패키지는 프로그램에 필요한 패키지를 적습니다. 공유 라이브러리는 프로그램 파일에서 읽습니다. `.rpm`은 `rpmbuild`가, `.deb`는 `packager-linux`가 부르는 `dpkg-shlibdeps`가 읽으며, `.deb`의 `Depends`에는 프로그램 전부의 것과 가장 낮은 glibc 버전이 들어갑니다. 읽을 수 없으면(도구가 없거나, 어느 패키지의 것인지 모르는 라이브러리가 있으면) 그 이유를 알리고 어떤 파일도 쓰기 전에 거부합니다. 실행 중에 여는 라이브러리는 파일에 적혀 있지 않으므로 애플리케이션이 `Dioxus.toml`에 더합니다. `.deb`는 dx의 `[bundle.deb] depends`이고, dx에 키가 없는 `.rpm`은 `[linux.store] rpm_requires`입니다. [leader 승인] (darkpyonix leader, 2026-12-27, compose-rust#1323) (fr22_6_6_deb_depends_on_the_libraries_of_its_programs, fr22_6_6_deb_is_refused_when_its_libraries_cannot_be_read, fr22_6_6_an_application_adds_packages_for_deb_and_rpm). CI는 계산기의 두 패키지를 아무것도 더하지 않은 Ubuntu와 Fedora에 설치하고, 빠진 라이브러리가 없는지와 창이 뜨는지 확인합니다. 데스크톱 환경이 있는 실제 배포판의 설치와 실행은 수동으로 확인합니다.
7. 세 OS의 직접 배포 패키지는 Velopack으로 만들고, 이전 버전에서 새 버전으로 가는 델타 패키지와 갱신 피드(nupkg 전체와 델타, `releases.{channel}.json`)를 함께 만듭니다. CI는 Velopack Rust SDK를 쓰는 작은 앱(`scripts/tests/velopack-fixture`)을 1.0.0과 1.0.1로 두 번 패키징하고(두 번째는 첫 번째의 전체 패키지를 두고 만들어 델타가 생깁니다), 각 OS에서 1.0.0을 설치해 1.0.1 피드로 갱신한 뒤 다시 실행해 1.0.1이 나오는지 봅니다. Windows는 `Setup.exe`, 전체와 델타 nupkg, `releases.win.json`, `.msi`가 생기는지 보고, `Setup.exe --silent`로 `%LocalAppData%\<packId>`에 설치한 1.0.0이 델타 하나로 1.0.1이 되는 것을 확인합니다(fr22_6_7_windows_setup_installs_and_a_delta_update_applies). Linux는 1.0.0 `.AppImage`가 갱신 뒤 같은 경로에서 1.0.1로 바뀌는 것을 확인합니다(fr22_6_7_linux_appimage_replaces_itself_with_the_update). macOS는 12번이 확인합니다. vpk에 넘기는 명령과 피드 읽기는 packager 단위 테스트가 봅니다(fr22_6_7_the_packager_builds_vpk_commands_and_reads_the_feed). macOS(`.dmg`에서 복사한 앱)와 Linux(`.AppImage`)는 기기에 이전 전체 패키지가 없어 첫 갱신을 전체 패키지로 받고, 델타는 그다음 갱신부터 쓰입니다. 이 두 번째 갱신은 CI가 확인하지 않습니다. 창이 있는 실제 앱이 갱신되어 다시 뜨는 것은 각 OS의 실제 기기에서 수동으로 확인합니다. Windows `.msi`는 `PerUser` 기본과 `PerMachine` 선택 설치가 각각 되는지도 Windows에서 수동으로 확인합니다. Linux `.AppImage`에는 zsync 갱신 정보가 없습니다.
8. macOS `.pkg`는 Mac App Store 제출 형식으로 만들며, 구조와 메타데이터는 `pkgutil --check-signature`와 `pkgutil --payload-files`로 CI에서 확인합니다. 스토어 제출과 승인은 Apple 계정이 있는 환경에서 수동으로만 확인할 수 있습니다.
9. Flatpak은 Flathub용 매니페스트로 만들고(런타임은 `org.freedesktop.Platform`/`Sdk` 25.08입니다. 26.08은 Flathub의 appstream 목록에는 있으나 `flathub` 원격에 ref가 아직 없어 설치되지 않으므로, 설치되는 가장 새 런타임을 씁니다)  `flatpak-builder`로 빌드되는 것을 CI에서 확인합니다. 설치와 실행은 수동으로 확인합니다. 패키지 메타데이터는 같은 입력에서 같은 출력을 만듭니다. 릴리스 날짜는 현재 시각이 아니라 `SOURCE_DATE_EPOCH` 같은 주어진 값(없으면 빌드 사실의 시각)에서 정해지고, 해석할 수 없는 값은 안전한 기본으로 떨어집니다(Flathub 제출 요건, fr22_6_9_release_dates_are_reproducible). Linux 애플리케이션 식별자는 Flatpak과 D-Bus 이름 규칙(점으로 나뉜 세 요소 이상, 요소는 숫자로 시작하지 않음, 앞쪽 요소에는 `-` 금지, 특수문자 금지)을 따르며 어긋나면 만들지 않습니다(fr22_6_9_application_ids_follow_flatpak_and_dbus_rules).
10. `.msi`는 `vpk pack --msi`로 만들며, 5번과 7번의 검사 대상입니다. CI는 `packager-macos.yml`의 Windows 잡(`Velopack packaging and self-update (windows-latest)`, 단계 `Build and check .msi package (PerUser and PerMachine)`)에서 `--instLocation PerUser`와 `PerMachine` 두 가지를 만들고, `scripts/tests/msi-info.ps1`이 Windows Installer의 Property 테이블을 읽어 ProductName, Manufacturer, ProductCode, UpgradeCode가 있고 ProductVersion이 `vpk pack --packVersion`으로 시작하는지 봅니다(2026-12-26 CI 실행 51820927794, 작업 160207549226에서 두 가지 모두 통과. 설치 범위는 `ALLUSERS`와 `MSIINSTALLPERUSER`로 확인). 설치해 보는 것은 수동입니다.
11. 템플릿과 메타데이터가 core-extended의 `extended/packaging/`에서 오고 그 커밋이 고정되어 있음을 CI가 확인합니다. **2026-11-25 오너 결정(Q5 (a), "a가 맞는 방식 아냐?"): 패키저가 그 템플릿을 실제로 채웁니다.** 템플릿 여섯 개(`Info.plist`, `app.desktop`, `app.metainfo.xml`, `flatpak-manifest.json`, `AppxManifest.xml`, `application.manifest`의 `.in`)와 자리표시자 표 `metadata-map.md`는 `scripts/packaging-templates/`에 복사해 두고, `PIN`이 포크 주소, 커밋, 경로, 파일마다의 git blob id를 적습니다. 이 고정은 렌더러의 고정(`renderer/scripts/build-compose.sh`)과 따로 둡니다. 템플릿을 고쳐도 렌더러를 다시 빌드하지 않게 하기 위해서입니다. 템플릿은 이 저장소에서 고치지 않고 포크에서 고친 뒤 `scripts/check-packaging-templates.py --bump <커밋>`으로 고정을 옮깁니다. CI는 복사본이 `PIN`과 같은지(손으로 고친 파일, 고정되지 않은 파일, 빠진 파일은 실패), 그리고 `PIN`이 그 커밋의 포크와 같은지(포크에서 바뀌었거나 새로 생긴 템플릿은 실패) 확인합니다(fr22_6_11_the_copy_matches_its_pin, fr22_6_11_a_template_edited_here_fails, fr22_6_11_an_unpinned_template_fails, fr22_6_11_a_template_changed_in_the_fork_without_the_pin_fails, fr22_6_11_the_pin_matches_the_fork_on_github, `scripts/tests/packaging-templates.test.sh`). 패키저는 템플릿 글자를 먼저 채우고(값을 형식에 맞게 이스케이프한 뒤 그대로 넣고, 채우지 못한 자리표시자는 오류), 그 뒤에는 더하기만 합니다. 템플릿에 없는 줄, 키, 요소를 더하거나 템플릿이 비워 둔 요소 안에 자식을 넣는 것은 되고, 템플릿이 채운 것을 바꾸거나 빼는 것은 안 됩니다. 패키저마다 이것을 확인하는 시험을 둡니다(macOS `Info.plist`: fr22_6_11_the_plist_is_the_forks_template_filled_then_added_to, fr22_6_11_a_bundle_without_a_category_gets_the_templates_default, fr22_6_11_a_display_name_other_than_the_name_is_refused, fr22_6_11_an_unfilled_placeholder_is_an_error, `scripts/packager-macos/tests/test_plist.py`; Linux desktop 항목, metainfo, Flatpak 매니페스트: fr22_6_11_the_desktop_entry_is_its_template_then_additions, fr22_6_11_the_desktop_entry_follows_its_template, fr22_6_11_the_metainfo_keeps_every_line_its_template_renders, fr22_6_11_the_metainfo_follows_its_template, fr22_6_11_the_flatpak_manifest_holds_its_template, fr22_6_11_the_flatpak_manifest_follows_its_template, fr22_6_11_an_unfilled_placeholder_stops_the_packager, `scripts/packager-linux/tests/templates.rs`; Windows `AppxManifest.xml`: fr22_6_11_the_manifest_is_its_template_filled, fr22_6_11_additions_keep_every_template_line_in_order, fr22_6_11_the_manifest_follows_its_template, fr22_6_11_the_template_names_the_assets_the_packager_makes, `scripts/packager-windows/src/manifest.rs`. 자리표시자가 없는 `application.manifest`는 크레이트가 이 디렉터리를 읽을 수 없어 `compose-rust/build/application.manifest`에 그대로 복사해 두고, 둘이 다르면 fr22_6_11_the_crate_application_manifest_is_the_template가 실패합니다). 템플릿이 우리가 내보내는 것을 표현하지 못하는 곳(Flathub가 받지 않는 `dir` 소스, `asInvoker`가 없는 `application.manifest`, 고정된 MSIX 배경색)은 포크의 템플릿을 고칩니다(리더 결정 2026-11-25).
12. **실험 중:** ad-hoc 서명한 `.app`을 `.dmg`에서 설치한 Apple Silicon 기기가 Velopack 갱신을 받고, 갱신 뒤에도 실행됩니다(quarantine 속성 포함). Velopack 문서는 서명과 공증이 없는 macOS 앱은 실행되지 않는다고 하므로 CI로 확인합니다. 갱신 패키지에 들어가는 앱이 서명된 앱이어야 하므로, ad hoc 서명은 vpk가 UpdateMac을 넣은 뒤, nupkg와 portable `.zip`을 만들기 전에 vpk가 합니다(`vpk pack --signAppIdentity -`, `codesign --deep`). `.dmg`는 그 portable `.zip`의 앱을 그대로 담습니다. CI(macOS arm64 러너)는 `.dmg`의 앱을 복사해 quarantine 속성을 붙이고, 1.0.0으로 실행하고, 1.0.1 피드에서 갱신한 뒤, 갱신된 앱이 `codesign --verify --deep --strict`를 통과하고 1.0.1로 실행되는 것을 확인합니다(fr22_6_12_adhoc_signed_app_receives_velopack_update_and_launches). CI는 앱 안의 실행 파일을 직접 실행하므로, Gatekeeper의 첫 열기 확인(Finder에서 열기, 개인정보 보호 및 보안의 그래도 열기)과 갱신 뒤 Finder에서 다시 여는 것은 사람이 실제 기기에서 확인합니다. CI가 통과하기 전에는 이 항목을 통과로 보지 않습니다.
13. Windows 실행 파일은 DPI 매니페스트(PerMonitorV2 `dpiAwareness`, 구형을 위한 `dpiAware` `true/pm`, `asInvoker`)를 리소스 1번(`RT_MANIFEST`, 언어 0x0409)으로 품습니다. 리소스 파일은 링커가 알아보는 32바이트 빈 항목으로 시작합니다. WACK의 `DPIAwarenessValidation`이 통과해야 합니다. Windows SDK 버전은 문자열이 아니라 숫자 순서로 비교해 가장 새 것을 고릅니다(fr22_6_13_the_manifest_declares_per_monitor_v2_awareness, fr22_6_13_the_resource_file_starts_with_the_empty_entry, fr22_6_13_the_resource_file_holds_the_manifest_as_resource_one, fr22_6_13_sdk_versions_order_numerically). WACK은 CI의 Windows 러너(`windows-latest`)에서 `.msix`와 `.msixbundle`에 `appcert.exe`로 돌고(`.github/workflows/package-windows.yml`의 `Package, sign and certify (stand-in)` 잡, 단계 `Windows App Certification Kit (package)`와 `(bundle)`; 렌더러를 실은 샘플은 `package-windows-host.yml`의 `Windows App Certification Kit (DPI awareness must pass)` 단계), 필수 테스트가 FAIL이면 잡이 실패하고 `DPIAwarenessValidation`은 PASS여야 합니다(`run-wack.ps1 -RequirePass`). 러너 이미지의 Windows SDK에 `appcert.exe`가 들어 있어 따로 설치하지 않습니다. 2026-12-26 CI 실행 51820927794에서 통과했습니다. stand-in의 `.msix`와 `.msixbundle`(작업 160207972370), 렌더러를 실은 notepad의 `.msixbundle`(작업 160217440611) 모두 전체 결과와 `DPIAwarenessValidation`이 PASS입니다. notepad에서는 선택 테스트 `Blocked executables` 하나가 FAIL이고, 선택 테스트라 전체 결과에는 들어가지 않습니다. Store 제출 자체와 Store의 갱신은 Partner Center 계정이 필요해 수동입니다.
14. macOS `.app`의 모든 실행 코드(실행 파일, dylib, 프레임워크)는 ad hoc으로 서명되고, 서명된 앱이 실제로 실행됩니다. 서명이 깨진 코드는 이름과 함께 보고합니다. 서명의 배포 가능성은 12번이 따로 확인합니다(fr22_6_14_every_piece_of_code_is_signed_ad_hoc, fr22_6_14_the_signed_application_runs).

#### 22.7 가이드에서 샘플을 브라우저로 실행합니다 (`Draft`)

가이드 사이트는 완성된 샘플을 웹으로 빌드해 함께 게시합니다. 읽는 사람이 아무것도 설치하지 않고 브라우저에서 샘플을 바로 실행할 수 있게 하려는 것입니다(소유자, 2026-09-20: "guide 문서에 샘플 앱들 제작 완료된거 web으로 내보내서 예제들 바로 볼 수 있도록 해줘", 이슈 #20). 페이지는 `build-sample-pages.sh`가 만드는 것과 같습니다.

결정:

- (a) Pages는 wasm을 직접 빌드하지 않고 태그의 릴리스(`samples-latest` 또는 해당 릴리스)에서 웹 샘플 아카이브를 가져옵니다. 이유: 배포가 수십 분 걸리는 빌드를 반복하지 않고, 게시되는 샘플이 main에서 온 태그의 것입니다.
- (b) 배포는 지금처럼 main에서만 합니다.
- (c) 빌드되지 않은 샘플이 있으면 배포가 실패합니다. 조용히 건너뛰면 고장이 가려지고, 샘플은 웹에서 빌드되어야 합니다(#2).

수용 기준:

1. Pages 배포는 `samples/` 아래 `src/main.rs`가 있는 샘플마다 `/samples/<name>/`에 실행 가능한 페이지를 싣습니다. 하나라도 빠지면 배포가 실패합니다(`fr22_7_1_pages_publishes_every_sample`).
2. 가이드에 영어와 한국어 샘플 페이지가 있고, 샘플마다 실행 링크와 한 줄 설명을 두며 기존 탐색과 스타일을 따릅니다. 목록은 1번의 샘플 집합과 같습니다(`fr22_7_2_guide_lists_every_published_sample`).
3. 배포는 main에서만 일어나고, 다른 브랜치의 실행은 산출물만 만듭니다.
4. 각 샘플 페이지가 Chromium에서 뜨고 첫 화면을 그리는지는 수동으로 확인합니다. CI는 페이지의 파일 구성을 검사합니다.

**2026-09-22: 샘플이 일곱 플랫폼 전부에서 돕니다.** 데스크톱 넷(macOS arm64, Linux x64, Linux arm64, Windows x64)과 Android, iOS 시뮬레이터, 브라우저입니다. statistics 샘플을 iOS 시뮬레이터와 Android 에뮬레이터와 Chromium에서 각각 띄워 같은 세이지와 주황과 파우더 블루가 나오는 것을 확인했습니다. 통합 샘플이 플랫폼과 무관하게 같은 디자인을 그린다는 것이 이것으로 처음 실증됐습니다.

**2026-09-23: 그러나 일곱 플랫폼 중 여섯이 사용자가 겪을 경로로 만들어진 것이 아니었습니다.** Android 하나를 지적받고 나머지를 전부 확인한 결과입니다. 샘플은 "사용자가 쓰는 방식으로 쓴 것"이어야 하는데, 릴리스 아티팩트는 저장소 안에만 있는 스크립트로 만들었습니다. 그래서 배포한 것이 사용자가 만들 것과 다르고, 사용자 경로가 깨져 있어도 아무도 모릅니다. 실제로 셋이 깨져 있었습니다.

| 플랫폼 | 릴리스를 만든 방법 | `dx`로 했을 때 | 상태 |
|---|---|---|---|
| Android | 우리 Amper 모듈에 cdylib을 넣어 빌드 | `dx build --platform android`로 APK가 나오고 에뮬레이터에서 같은 화면을 그림 | 2026-09-23 고침 |
| 데스크톱 | `cargo build` 뒤 `scripts/bundle-renderer.sh`로 렌더러를 옆에 넣고 install name 수정 | `.app`이 나오고 이 기계에서는 뜨지만, 렌더러 dylib을 빌드 트리의 절대 경로로 참조함 | 만들어지기는 하나 남에게 줄 수 없음 |
| iOS | `build-sample-ios.sh`가 `xcrun clang`으로 직접 링크하고 Info.plist를 직접 씀 | `dx build --platform ios` 링크 실패. `compose_rust_renderer_run`과 `..._request_frame`이 undefined | 사용자 경로 없음 |
| 웹 | 우리 Amper 빌드와 `build-sample-pages.sh` | `dx build --platform web`이 **성공을 보고하고** 뜨지 않는 페이지를 냄. Rust 모듈이 `compose_rust_renderer`를 import하는데 그것을 주는 모듈이 산출물에 없음 | 사용자 경로 없음, 게다가 조용히 실패 |

세 가지가 남습니다. 데스크톱은 번들이 자기 완결적이어야 합니다(`bundle-renderer.sh`가 하는 일이 크레이트 쪽으로 들어가야 하고, 저장소 스크립트로 남아 있으면 크레이트만 쓰는 사람에게는 없는 것입니다). iOS는 `dx`가 만드는 바이너리에 렌더러 아카이브가 링크되어야 합니다. 웹은 `dx`의 산출물에 Kotlin/Wasm 모듈과 그 둘을 싣는 페이지가 없습니다.

이를 위해 샘플은 라이브러리가 되고 데스크톱 바이너리는 그 한 줄이 됐습니다. Android의 Activity와 브라우저 페이지는 프로세스와 프레임 루프를 자기가 소유하므로 우리 `main`을 부를 자리가 없고, iOS는 렌더러가 정적 아카이브라 애플리케이션 자체가 라이브러리입니다.

macOS `.app`을 만들 때 `Info.plist`에 `NSHighResolutionCapable`을 `true`로 넣어야 합니다. 번들 없는 실행 파일은 AppKit이 기본으로 고해상도로 그리지만, 번들이 이 키를 말하지 않으면 1x로 그린 뒤 확대해서 둥근 모서리의 계단이 눈에 보입니다. 번들을 만들기 시작하는 순간 생기는 회귀이므로 번들러의 조건으로 둡니다.

iOS는 시뮬레이터용만 냅니다. 기기용 번들은 Apple이 발급한 인증서와 그 기기를 지목하는 프로비저닝 프로파일로 서명해야 하고 자체 서명은 거부됩니다.

샘플 네 개는 어휘가 실제로 쓸 만한지 확인하는 장치입니다. 지금까지 확인한 것은 "위젯이 동작하는가"였고, "이 어휘로 사람들이 실제로 쓰는 화면을 말할 수 있는가"는 확인하지 않았습니다. 그래서 샘플마다 참조 디자인을 못 박고, 그 화면이 나오는지를 기준으로 삼습니다. 참조 이미지는 `docs/references/design-systems/README.md`의 "Sample Apps"에 있습니다.

두 축이 동시에 움직입니다.

- **디자인은 플랫폼을 따릅니다.** 샘플은 디자인 시스템을 고르지 않습니다(FR-14의 `Theme::adaptive`). 같은 선언이 macOS에서 Liquid Glass로, Windows에서 Fluent로, Linux에서 GNOME/Breeze/Deepin으로 나옵니다. 계산기의 참조가 셋(Windows, macOS, Deepin)인 것은 그래서 모순이 아닙니다. **한 선언의 세 가지 결과**를 찍은 사진입니다.
- **레이아웃은 창 크기 클래스를 따릅니다.** 샘플은 `use_window_size()`(FR-20)만 읽습니다. 목적지 집합이 막대인지 레일인지 서랍인지, 시트가 어느 가장자리에서 오는지는 Renderer가 정합니다(FR-21).

#### 22.1 샘플별 참조와 형태

| 샘플 | 참조 | Compact | Medium | Expanded |
|---|---|---|---|---|
| `todo` | jordansinger/todo-macos-swiftui-sample, Dribbble ToDo Scheduler | 한 열, 하단 막대 없음. 목적지 목록은 왼쪽 아래 뒤로 버튼으로 여는 별도 화면, 추가는 오른쪽 아래의 떠 있는 버튼, 작성은 시트 | 한 열, 목적지는 레일 | 측정폭으로 좁힌 한 열, 목적지는 서랍 |
| `notepad` | iOS 26 메모, Fluent 2 Loop | 문서 하나, 문서 목록은 시트 | 문서 하나, 목록은 시트 | 목록과 문서가 나란히 |
| `calculator` | Windows 11 계산기, macOS 계산기, Deepin 계산기 | 한 열 키패드, 기록은 시트 | 함수열이 그리드에서 빠진 넓은 키패드 | 키패드 옆에 기록 |
| `chat` | Google Gemini 데스크톱/세로 | 한 열, 목적지는 토글 뒤의 사이드바(치워둠, FR-21.2.1) | 목적지는 레일 | 목적지는 서랍(사이드바) |

세 참조가 모두 공유하는 것이 화면의 뼈대입니다.

**2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자).** 표의 `todo`와 `chat` Compact 칸과 아래 계산기, 채팅, 할 일 항목은 원래 Compact의 목적지를 하단 막대로, 계산기의 메모리 줄을 세 참조 공통으로 적었습니다. 그 문구는 소유자의 지시가 아니었고 참조와 맞지 않았습니다. 세로 Gemini 참조에는 하단 막대가 없고 왼쪽 위의 토글이 사이드바를 엽니다. 할 일 참조 네 장에도 하단 막대가 없습니다. macOS 계산기 참조에는 메모리 줄이 없습니다.

- **계산기**: 읽는 자리(식 한 줄과 결과 한 줄, 둘 다 오른쪽 정렬)가 위, 키패드가 창 아래쪽에 붙습니다. 키는 창이 커져도 손가락보다 크게 자라지 않습니다. 세 참조가 전부 그 모양입니다. 메모리 줄은 참조에 있는 곳에만 섭니다. Windows와 Deepin 참조에는 읽는 자리 아래에 메모리 줄이 있고 macOS 참조에는 없으므로, 메모리 줄은 Fluent 2와 Deepin에서 서고 Liquid Glass와 Cupertino에서는 서지 않습니다. 참조가 없는 Material 3, GNOME, Breeze도 메모리 줄을 세우지 않습니다. 나머지 차이는 디자인 시스템이 정하는 색과 모서리입니다.
- **메모장**: 문서에 이름이 있고 그 이름이 문서 맨 위에 제목으로 섭니다. 문서는 여러 개이며 목록에서 고릅니다. 서식은 시트로 열립니다.
- **채팅**: 목적지 집합이 사이드바가 되고(Compact에서는 세로 Gemini 참조처럼 토글 뒤로 치워진 사이드바이며 하단 막대가 아닙니다), 대화가 비어 있으면 가운데에 이 화면이 무엇인지 적힌 자리가 서며, 작성란은 페이지 아래에 떠 있는 둥근 막대입니다.
- **할 일**: 화면 제목이 두 줄(무엇을 보고 있는지와 그 상태)이고, 작성은 좁은 창에서 시트로 물러납니다. 좁은 창에는 하단 막대가 없습니다. 참조처럼 목적지 목록(검색, 목적지, 새 목록)은 따로 선 화면이고, 페이지 왼쪽 아래에 떠 있는 뒤로 버튼이 그 화면으로 돌아가며, 오른쪽 아래에 떠 있는 추가 버튼이 작성을 엽니다.

#### 22.2 값은 역할로만 말합니다

샘플 코드에는 16진수 색도, 근거 없는 dp 상수도 없습니다. 색은 `ColorRole`, 글자는 `TypeRole`, 모서리는 `ShapeRole`, 간격은 `SpaceRole`입니다. 참조가 역할 어휘로 말할 수 없는 것을 요구하면 샘플에서 우회하지 않고, 역할을 스키마와 일곱 디자인 시스템 전부에 추가합니다(FR-14.1).

계산기 연산자 키는 기존의 네 `ButtonVariant`로 말할 수 없습니다. `Filled`는 모든 시스템에서 강조색 바탕이라 Windows 참조와 다르고, `Tonal`은 모든 시스템에서 중립 바탕이라 macOS 참조와 다릅니다. 따라서 `Operator` 변형을 추가합니다. 이것은 샘플이 색을 고르는 우회로가 아니라 디자인 시스템이 계산기 연산자를 해석하는 역할입니다.

| 디자인 시스템 | `Operator` 표현 |
|---|---|
| Cupertino, Liquid Glass | 강조색 바탕과 그 위의 글자색 |
| Fluent 2 | 숫자 키와 같은 중립 바탕과 본문 글자색 |
| Deepin | 숫자 키와 같은 중립 바탕과 강조색 글자색 |
| Material 3, GNOME, Breeze | 중립 바탕과 강조색 글자색 |

등호는 일곱 시스템 모두 기존 `Filled`를 사용합니다. 그래서 Fluent에서는 등호만 강조색으로 채워지고, macOS에서는 연산자와 등호가 모두 강조색으로 채워지며, Deepin에서는 등호만 채워지고 연산자는 파란 글리프로 남습니다. 변형의 와이어 태그는 기존 네 값 뒤의 `Operator = 5`이고, 이전 태그는 바꾸지 않습니다.

계산기의 숫자 키와 기능 키(`⌫`, `AC`, `%` 등)도 기존 변형으로 말할 수 없습니다(이슈 #600). 참조 셋 모두 숫자 키는 강조색이 없는 회색 채움이고, 기능 키는 숫자 키와 다른 두 번째 회색입니다. 그런데 `Tonal`은 Cupertino에서 강조색 글자, Liquid Glass에서 강조색을 낮은 불투명도로 깐 채움이라 강조색이 묻어 나옵니다. 샘플이 글자색을 `OnSurface`로 덮어 그것을 가려 왔고, 이것은 22.2가 금하는 우회입니다. 그래서 강조색이 없는 채운 변형 두 단계를 추가합니다.

- `Neutral = 6`: 강조색이 없는 채운 버튼. 바탕은 디자인 시스템의 중립 채움이고 글자는 본문 글자색입니다. 계산기의 숫자 키입니다.
- `NeutralSecondary = 7`: `Neutral` 옆에 놓여 그것과 구분되는 두 번째 중립 단계. 어느 쪽이 더 밝은지는 디자인 시스템이 정합니다. 계산기의 기능 키입니다.
- 두 값 모두 강조색을 쓰지 않습니다. 바탕도 글자도 테두리도, 눌린 상태도 그렇습니다. 기존 다섯 값의 태그와 그림은 바뀌지 않습니다.

| 디자인 시스템 | `Neutral` | `NeutralSecondary` |
|---|---|---|
| Liquid Glass, Cupertino | 반투명한 중립 채움(라이트에서 검정, 다크에서 흰색, 14.1-4 수용 기준 9와 같은 방식), 본문 글자색 | 같은 채움을 한 단계 더 진하게. 다크에서는 숫자 키보다 밝고, 라이트에서는 숫자 키보다 어둡습니다(macOS 계산기) |
| Fluent 2 | 기본(Standard) 버튼의 채움보다 밝은 중립 채움, 본문 글자색 | 기본 버튼의 채움(숫자 키보다 차분함, Windows 11 계산기) |
| Material 3 | `SurfaceVariant` 채움, `OnSurfaceVariant` 글자 | `SurfaceVariant` 위에 `OnSurface` 12% 상태 층을 얹은 채움, `OnSurface` 글자. `OutlineVariant`는 다크에서 `SurfaceVariant`와 같은 색이라 두 단계를 가르지 못합니다 |
| GNOME, Breeze | 그 시스템의 기본 버튼 채움 | `SurfaceVariant`보다 한 단계 진한 중립 채움 |
| Deepin | 지금의 숫자 키와 같은 기본 채움(`Tonal`과 같은 그림) | `Neutral`과 같습니다. 참조의 Deepin 계산기는 두 키를 구분하지 않습니다 |

Gemini 참조의 배경과 검색도 샘플이 색과 크기를 정해서는 만들 수 없습니다. `NavigationStyle`은 페이지 배경 그라데이션의 시작과 끝 역할을 선택할 수 있고, 값이 없으면 기존 단색 배경을 그대로 씁니다. Liquid Glass는 `Background`에서 `PrimaryContainer`로 이어지는 그라데이션을 선택하고, 반투명 탐색 컨테이너가 그 위에 놓입니다. 따라서 넓은 창에서는 색조가 든 반투명 사이드바 뒤로 페이지가 비치고, 좁은 창에서는 같은 그라데이션이 한 열 페이지의 바탕이 됩니다.

`IconRole::Search`인 목적지는 검색이라는 의미를 이미 싣고 있습니다. Host는 검색 항목 하나와 클릭했을 때 열 검색 시트만 선언하고, 그 항목은 모든 디자인 시스템과 모든 크기에서 보통 목적지로 남습니다.

이 문단은 원래 Liquid Glass의 Expanded 탐색이 그 목적지를 `ShapeRole::Full` 검색 막대로 그린다고 규정했습니다. 근거는 그 플랫폼의 사이드바가 검색을 그렇게 둔다는 기억이었고, 확인해 보니 사실이 아닙니다(INTENT D14). 메모 앱의 사이드바에는 검색 필드가 없고, 검색은 본문 열의 툴바에 있습니다. 클론 코딩의 참조도 검색을 평범한 행으로 둡니다. 목적지 목록 한가운데에 혼자 칠해진 막대를 세우면 선택 표시와 구분되지 않는 두 번째 상태가 생기고, 실제로 그렇게 보였습니다.

#### 22.3 수용 기준

1. 계산기 화면이 식 줄, 결과 줄, 키패드 순서로 나옵니다. 참조에 메모리 줄이 있는 Fluent 2와 Deepin에서는 결과 줄과 키패드 사이에 메모리 줄이 서고, 메모리 키가 실제로 값을 저장하고 되불러옵니다. Liquid Glass와 Cupertino(macOS 참조에 메모리 줄이 없습니다)와 참조가 없는 Material 3, GNOME, Breeze에는 메모리 줄이 없습니다. 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자). 이전 문구는 세 참조 모두에 메모리 줄을 요구해 macOS 참조와 맞지 않았습니다.
2. 계산기의 키패드가 창 아래쪽에 붙고, 읽는 자리가 남는 높이를 가져갑니다. 참조 셋의 비율(읽는 자리 하나에 키패드 둘에서 셋)을 따릅니다.
3. 메모장이 문서를 여러 개 들고, 문서 이름이 페이지 맨 위 제목으로 섭니다. Expanded에서 목록이 문서 옆에 서고, 그보다 좁으면 시트로 물러납니다. 서식 제어는 별도 시트에서 문서의 글자 역할을 바꿉니다.
4. 채팅의 목적지 집합이 하나의 `Navigation` 선언이고, 대화가 비어 있을 때 가운데에 안내가 섭니다. Compact에서 목적지 집합은 하단 막대가 아니라 세로 Gemini 참조처럼 토글 뒤의 사이드바입니다. 샘플은 크기 클래스로 분기하지 않고, `Navigation`에 `CompactNavigation::Sidebar`를 고릅니다(FR-21.2.3). 그래서 이 기준은 일곱 디자인 시스템 전부에서 성립하고, 토글은 페이지 내용과 겹치지 않습니다(이슈 #526). Medium과 Expanded는 22.1 표 그대로입니다. 이전 문구는 이것을 툴킷의 Compact 표현이라고 적었습니다. 툴킷의 기본은 FR-21.2 그대로이고, 이 표현은 샘플이 명시적으로 고른 것입니다. 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자). 이전 22.1 표는 Compact를 하단 막대로 적어 참조와 맞지 않았습니다.
5. 채팅의 작성란이 `ShapeRole::Full`의 떠 있는 막대이며, 보내기는 그 안에 있습니다.
6. 할 일의 제목이 두 줄이고, Compact에서 작성이 시트로 물러납니다. Compact에는 하단 막대가 없습니다. 샘플이 `Navigation`에 `CompactNavigation::None`을 고르므로(FR-21.2.3) 이 기준은 일곱 디자인 시스템 전부에서 성립합니다(). 목적지 목록은 따로 선 화면이고, 페이지 왼쪽 아래의 떠 있는 뒤로 버튼이 그 화면으로 가며, 오른쪽 아래의 떠 있는 추가 버튼이 작성을 엽니다. 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자). 할 일 참조 네 장에는 하단 막대가 없습니다.
7. 네 샘플이 일곱 디자인 시스템 × 두 색 구성 × 세 폭 전부에서 기록되고 그려집니다(`scripts/sample-shots.sh`).
8. 적응형 샘플 네 개(22.1)의 소스 어디에도 16진수 색 리터럴이 없습니다. `scripts/tests/samples-speak-in-roles.test.sh`가 그 넷을 검사합니다. 통합 샘플은 22.5를 따릅니다.
9. 계산기의 `Operator` 키가 Cupertino, Fluent 2, Deepin에서 22.2 표의 서로 다른 표현으로 나옵니다. Fluent 2에서 강조색 바탕은 등호 하나뿐입니다.
10. Liquid Glass 채팅은 역할에서 온 그라데이션 위에 반투명 탐색 컨테이너를 그립니다. `Search` 목적지는 다른 목적지와 같은 행으로 그려지며, 어느 크기에서도 자기만의 막대나 테두리를 갖지 않습니다.
11. 채팅의 검색 목적지를 누르면 검색 필드가 있는 시트가 열리고, 입력한 문자열로 대화 목적지가 걸러집니다.
12. 통합 샘플은 참조 그림의 강조색과 면 색을 자기 `palette` 모듈에서 리터럴로 이름 짓고, 그 값을 고정하는 테스트를 가집니다.
13. 일곱 디자인 시스템 모두에서 `Neutral`과 `NeutralSecondary`의 바탕, 글자, 테두리, 눌린 바탕 어디에도 그 테마의 `Primary` 색이 섞이지 않고, Deepin을 뺀 여섯 시스템에서 두 값의 바탕이 서로 다릅니다(렌더러 테스트 `fr22_2_neutral_button_tiers_carry_no_accent`). 계산기 샘플은 숫자 키에 `Neutral`, 기능 키에 `NeutralSecondary`를 쓰고 키의 글자색을 직접 고르지 않습니다(`fr22_calculator_digits_and_functions_use_neutral_tiers`). macOS, Windows, Deepin 화면 캡처로 확인하고 기록합니다.
13. 통합 샘플의 하단 막대는 아이콘만 있고, 선택된 목적지는 그 참조의 강조색으로 그려집니다. `selfcare`는 예외입니다. 그 막대의 선택된 목적지는 참조처럼 아이콘 아래에 라벨을 단 채 알약 안에 서고, 선택되지 않은 목적지는 아이콘만 있습니다(22.5). 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자).
14. 통합 샘플에는 `PrimaryContainer`, `SecondaryContainer`, `TertiaryContainer`로 칠한 카드나 패널이 없습니다. `minimal`도 다른 통합 샘플과 똑같이 이 기준을 따릅니다(22.5).

#### 22.5 통합 샘플은 참조 그림의 색을 자기 이름으로 말합니다

22.2는 적응형 샘플 네 개의 규칙입니다. 그 넷은 플랫폼의 디자인 시스템을 따르므로, 색을 역할로 말해야 일곱 시스템 어디에서나 자기 색으로 나옵니다.

통합 샘플 일곱 개는 반대입니다(FR-14.3). 참조 그림 한 장이 그 샘플의 디자인이고, 그림은 자기 강조색과 자기 면 색을 이미 가지고 있습니다. 그것을 역할로 말하면 활성 디자인 시스템의 팔레트가 대신 들어옵니다. 일곱 개가 전부 그렇게 되어 있었습니다. 강조색은 전부 테마의 파랑이었고, 카드와 패널은 `PrimaryContainer`와 `SecondaryContainer`에서 와서 연보라와 하늘색과 분홍으로 떴습니다. 참조에는 그 색이 한 군데도 없습니다.

- **그림이 리터럴 색을 보여 주는 자리는 샘플이 그 색을 자기 코드에서 이름 짓습니다.** FR-13.1의 `Paint::Literal`이 그 탈출구이고, 통합 샘플이 그 탈출구가 필요한 자리입니다.
- **한 샘플이 공유하는 색은 그 샘플의 `palette` 모듈 하나에 모읍니다.** 트리 곳곳에 흩어진 16진수는 고칠 때 한 군데가 남습니다.
- **그 값은 테스트가 고정합니다.** 리터럴인지와 ARGB 값 둘 다를 단언하므로, 누군가 역할로 되돌리면 테스트가 먼저 말합니다.
- **하단 막대도 참조가 정합니다.** 참조의 막대는 아이콘만 있고 라벨도 선택 알약도 위쪽 구분선도 없습니다. `Navigation`은 활성 디자인 시스템의 막대를 그리므로(FR-21), 그 막대를 요구하는 참조는 `Navigation`으로 말할 수 없습니다. 통합 샘플은 자기 막대를 아이콘과 누를 수 있는 것으로 직접 그립니다.
- **`selfcare`의 막대는 이 규칙의 예외입니다.** 그 참조의 막대는 선택된 목적지를 아이콘과 그 아래 라벨("Home", "Profile")로 알약 안에 그리고, 선택되지 않은 목적지는 아이콘만 둡니다. 샘플은 그 막대를 그대로 직접 그립니다. 알약과 선택된 아이콘과 라벨의 색은 참조의 색이며 `palette` 모듈이 이름 짓습니다. 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자). 이전 문구는 일곱 통합 샘플 모두에 아이콘만 있는 막대를 요구해 이 참조와 맞지 않았습니다.
- **`minimal`은 자기 참조 시트를 따릅니다.** 참조는 검정, 흰색, 회색만 쓰는 단색 구성 요소 모음(Adobe XD Minimal iOS Design System)입니다. 활성 디자인 시스템의 역할 색을 늘어놓는 견본 묶음(디자인 시스템 스와치)은 참조에 없으므로 두지 않습니다. 그래서 22.3의 14번이 다른 통합 샘플과 똑같이 `minimal`에도 적용됩니다. 2026-11-13: 참조 그림을 따르도록 고쳤습니다(소유자). 견본 묶음은 소유자의 지시가 아니었고 참조와 맞지 않았습니다.
- **적응형 샘플 네 개는 22.2 그대로입니다.** 리터럴은 통합 샘플의 예외이지 새 기본값이 아닙니다.

#### 22.4 지금까지 확인된 것

1번부터 6번, 8번부터 11번까지 자동 검사로 확인했습니다. Rust 전체 검사는 `DXC_SKIP_KOTLIN=1 ./scripts/check.sh`로 통과했고, Renderer JVM 빌드와 157개 테스트도 통과했습니다. Renderer의 대상을 제한하지 않은 Kotlin 빌드도 Web, iOS, Android, JVM을 모두 컴파일했습니다.

12번부터 14번은 샘플마다 따로 확인합니다. 샘플의 팔레트 테스트와 막대 테스트가 그 샘플에 대해 통과하면 그 샘플이 확인된 것입니다.

**7번의 화면 비교는 아직입니다.** 이 작업에서는 네이티브 Renderer를 만들거나 화면을 띄우지 않습니다. 중앙에서 한 번 만든 Renderer로 참조와 같은 폭의 화면을 찍어 비교하기 전까지 이 요구사항은 `Done`이 아닙니다.

### FR-11 스키마 확장 (서드파티 위젯) (`Agreed`)
스키마에 없는 Compose 컴포넌트는 **E1 확장 스키마 패키지**로 추가합니다. 확장은 런타임 플러그인이 아니라 Host와 Renderer의 소스 빌드에 함께 들어가는 한 쌍입니다. Rust 쪽 선언이 위젯 태그, 속성 태그, 타입이 붙은 Dioxus 컴포넌트를 소유하고, Kotlin 쪽 구현이 그 태그와 속성을 실제 `@Composable` 호출로 해석합니다.

| 안 | 방식 | 장점 | 단점 |
|---|---|---|---|
| E1 확장 스키마 패키지 | 위젯 정의(Rust)와 인터프리터 구현(Kotlin)을 한 쌍으로 묶은 확장 단위. 빌드 시 코드젠으로 스키마에 병합 | 타입 안전(FR-7 그대로), 오버헤드 없음 | Host와 Renderer 재빌드 필요 |
| E2 Kotlin 어노테이션 기반 역생성 | `@DioxusWidget` 붙인 `@Composable` 함수에서 KSP로 Rust 컴포넌트와 스키마 생성 | Compose 라이브러리 래핑 비용이 최소 | 단일 소스가 Kotlin으로 뒤집힘(D6와 충돌 검토 필요), 파라미터 타입 매핑 한계 |
| E3 동적 Slot 위젯 | `Custom { kind: "id", props: bytes }` 범용 노드, Renderer 측 레지스트리 | 스키마 변경 없이 추가 | 타입 안전이 런타임 검사로 격하 (C3 위반 소지) |

현재 `dioxus-compose/src/codegen.rs`는 Rust의 정적 스키마 표를 순회해 `Protocol.gen.kt`를 만드는 단방향 생성기입니다. 이 구조에서는 E1이 D6와 FR-7을 그대로 보존합니다. 새 태그가 표와 스키마 해시에 들어가고, 기존 `Create`와 `SetProp`의 고정 레이아웃을 그대로 사용하며, 표에 없는 태그는 계속 `ProtocolError`입니다.

E2를 기본 경로로 삼으면 KSP가 Rust 열거형, Dioxus element, 컴포넌트 API까지 역생성해야 합니다. Kotlin 타입 중 Rust와 와이어 타입으로 손실 없이 옮길 수 없는 타입도 별도 규칙이 필요합니다. 이는 현재 생성 방향을 뒤집고 Rust 단일 소스를 깨므로 채택하지 않습니다. 나중에 많은 Compose API를 감쌀 때에도 E2는 Kotlin을 런타임에 등록하는 장치가 아니라, 검토해서 커밋할 E1 Rust 선언 초안을 만드는 오프라인 도구로만 허용합니다. E3는 임의 바이트와 문자열 식별자가 고정 스키마를 우회하므로 채택하지 않습니다.

#### 11.1 저작 단위와 빌드 비용
확장 작성자는 다음 두 소스 파일을 책임집니다.

1. Host의 Rust 확장 파일 하나: 추가 전용 범위의 위젯 태그와 속성 태그, Dioxus element, 타입이 붙은 `#[component]`를 선언합니다. 속성은 기존 `PropertyValue`의 `String`, `bool`, `i64`, `f32` 중 하나로 내립니다.
2. Renderer의 Kotlin 확장 파일 하나: 생성된 `WidgetKind`와 `PropertyKind`를 처리하고 실제 Compose 라이브러리의 `@Composable`을 호출합니다. 외부 라이브러리라면 Renderer 빌드 의존성도 추가합니다.

`cargo run -p dioxus-compose --bin codegen`은 별도 저작 파일을 요구하지 않고 이 Rust 선언을 정규 스키마에 병합해 `Protocol.gen.kt`를 다시 만듭니다. 생성 파일은 커밋합니다. 태그를 추가하거나 속성 계약을 바꿀 때마다 Host 라이브러리와 모든 플랫폼 Renderer를 함께 다시 빌드하고 배포해야 합니다. 앱의 UI 코드만 바뀌고 확장 스키마가 그대로면 Renderer를 다시 빌드할 필요가 없습니다. 이미 배포된 Renderer에는 새 컴포넌트를 로드하거나 등록할 방법이 없습니다.

#### 11.2 태그와 호환성
- 기본 스키마 태그는 그대로 유지합니다. 확장 위젯과 속성은 추가 전용 태그를 쓰며 기존 태그를 재사용하거나 재정렬하지 않습니다.
- 확장 메타데이터는 `WIDGET_SCHEMA`, `PROPERTY_SCHEMA`, `SCHEMA_HASH`에 포함됩니다. Host와 Renderer 중 한쪽만 갱신하면 핸드셰이크가 화면을 만들기 전에 실패합니다.
- 확장도 `Create` 12바이트와 `SetProp` 24바이트 레코드만 사용합니다. 별도 payload, 동적 map, 직렬화 포맷을 만들지 않습니다.
- Renderer는 생성된 열거형의 모든 확장 위젯을 명시적으로 해석해야 합니다. 생성 코드는 Compose 구현을 추론하지 않습니다.

#### 11.3 수용 기준
- M0에 없는 실제 Compose 컴포넌트 하나를 Rust의 타입이 붙은 컴포넌트로 선언하고, RSX에서 사용하면 추가 위젯 태그와 속성 태그를 가진 고정 레이아웃 Mutation이 나옵니다.
- 코드젠 결과에 같은 `WidgetKind`, `PropertyKind`, 디코더 분기가 생기며 생성 파일 일치 테스트가 통과합니다.
- 확장을 포함한 스키마 해시는 확장이 없던 스키마 해시와 다르고, 잘못된 핸드셰이크는 초기화에 실패합니다.
- 선언되지 않은 위젯 태그와 속성 태그는 Rust와 Kotlin 디코더에서 `ProtocolError`로 남습니다.
- Renderer 구현에는 생성된 종류별 분기와 Compose 호출이 필요하다는 사실을 문서와 빌드가 숨기지 않습니다.

### FR-23 브러시, 폰트, 재질 (`Draft`)

> **검증 기록(#58).** 선형 브러시 해석과 미등록 ID 보고는 `fr23_a_gradient_is_read_into_a_brush`, `fr23_an_unregistered_brush_is_reported_rather_than_guessed`로 확인했습니다. 여섯 시스템의 `Surface` 픽셀과 브러시 사용 중 Host의 무할당은 확인하지 않았습니다. 글꼴 해석, 다른 역할 유지, 폴백은 `fr23_a_role_resolved_to_a_registered_font_is_written_in_it`, `fr23_naming_a_font_for_one_role_leaves_the_others_alone`, `fr23_an_id_that_names_nothing_leaves_the_role_on_the_system_face`로 확인했습니다. 재질의 시스템별 채움 및 불투명 대체는 `fr23_the_same_material_gives_a_different_fill_in_each_system`, `fr23_a_surface_that_cannot_blur_falls_back_to_an_opaque_fill`로 확인했습니다.

13.7이 셋을 뺐고, 셋 다 같은 이유였습니다. 값이 `(u64, u64)` 모디파이어 슬롯에 들어가지 않는다는 것입니다. 그것은 맞지만 기능을 빼는 근거는 아닙니다. FR-16이 이미 리소스를 등록하고 id로 참조하는 길을 냈고, 셋 다 그 길을 씁니다. 레코드는 고정 길이로 남고 PR-4는 그대로입니다.

#### 23.1 그라데이션과 이미지 브러시
- `Paint`에 세 번째 종류를 더합니다. 지금은 `Role`과 `Literal` 둘이고, `Asset(id)`가 셋째입니다. 위 워드가 종류를 말하는 구조는 그대로입니다.
- 브러시는 FR-16의 에셋으로 등록합니다. 선형·방사형 그라데이션은 정지점 목록이고, 이미지 브러시는 이미 등록된 그림의 id와 타일 방식입니다.
- 쓰이는 자리는 `Paint`가 쓰이는 모든 자리입니다. `background`, `border_color`, `color`, 그리고 FR-17의 드로잉 명령입니다.
- 타원 방사형(소유자 승인 2026-10-25, 이슈 #93). 방사형 브러시 머리의 남는 네 번째 칸을 `radius_y`로 씁니다. 0이면 원이고(`radius`만 씁니다), 0보다 크면 가로 반지름이 `radius`, 세로 반지름이 `radius_y`인 타원입니다. 새 레코드도 새 에셋 종류도 없고, 기존에 0으로 보내던 칸의 뜻을 정하는 것이라 기존 브러시는 그대로 원입니다. CSS `radial-gradient(ellipse ...)`가 기본 모양이라 필요합니다. 음수나 NaN은 `ProtocolError`이고 그 브러시는 원으로 그립니다. 수용 기준: `radius_y`가 `radius`와 다른 브러시가 타원으로 그려지고 `radius_y = 0`은 원과 픽셀이 같습니다(fr23_elliptical_radial_gradient_uses_radius_y).
- 수용 기준: 정지점 세 개짜리 선형 그라데이션을 배경으로 받은 `Surface`가 여섯 디자인 시스템 모두에서 그라데이션으로 그려집니다. 등록되지 않은 id를 받으면 프로세스를 중단하지 않고 `ProtocolError`를 보냅니다. 브러시를 쓰는 프레임이 정상 상태에서 Host 쪽 할당을 하지 않습니다.

#### 23.2 폰트
- `TypeRole`은 그대로입니다. 더하는 것은 애플리케이션이 자기 폰트를 **등록**하고, 역할이 그것으로 해석되게 하는 길입니다. 이름을 보내지 않으므로 존재 검증이 런타임으로 밀리지 않습니다.
- 등록은 FR-16의 에셋이고, 종류가 하나 늘어납니다(`AssetKind::Font`).
- 역할을 가진 텍스트의 글꼴은 테마 단위입니다. `Theme`에 역할별 폰트 에셋 id를 선택적으로 실어 보냅니다. 역할을 가진 텍스트에는 노드마다 폰트를 지정하는 길을 내지 않습니다. 그것은 13.5가 막는 것과 같은 종류입니다. **역할이 없는 텍스트(`TypeRole::None`, HTML 경로)는 예외로, 노드와 스팬마다 글꼴을 받습니다(FR-40, INTENT D20, 2026-10-03 소유자 결정).**
- 수용 기준: 등록한 폰트로 `Display` 역할을 해석하게 한 애플리케이션의 제목이 그 폰트로 그려지고, 나머지 역할은 시스템 폰트로 남습니다. 없는 id는 `ProtocolError`이고 텍스트는 시스템 폰트로 그려집니다.

#### 23.3 재질 (흐림)
- `Modifier::Material(MaterialRole)`입니다. 값이 아니라 역할이고, 다른 모든 프리미티브와 같은 규칙입니다. 역할은 `Thin`, `Regular`, `Thick`, `Chrome` 넷입니다.
- 해석은 디자인 시스템의 몫입니다. Cupertino와 Liquid Glass는 흐림이고, Material 3는 고도와 톤 얹기이며, GNOME은 불투명 표면입니다. 같은 선언이 시스템마다 자기 모습으로 나오는 것이 FR-14의 전부입니다.
- 14.1이 정한 것을 뒤집지 않습니다. 흉내 낸 반투명을 "Liquid Glass를 구현했다"고 말하지 않는다는 규칙은 그대로이고, 이것은 그 주장이 아니라 흐림을 말할 어휘입니다.
- 수용 기준: 같은 `Material(Regular)` 선언이 여섯 시스템에서 서로 다른 픽셀을 냅니다. 흐림을 지원하지 않는 환경에서 대비를 지키는 불투명 대체가 나옵니다(14.1의 3번 그대로).

#### 23.3.1 앱이 고르는 흐림: `Backdrop` (`Done`, 이슈 #300, [leader, 2026-11-22])

> **검증 기록(#58, 2026-12-27).** 수용 기준 1은 양쪽의 `fr23_3_1_backdrop_round_trips`와 `fr23_3_1_backdrop_values_out_of_range_are_a_protocol_error`, 2는 `fr23_3_1_backdrop_blurs_the_same_on_every_design_system`, 3은 `fr23_3_1_reduced_transparency_draws_the_tint_only`, 4는 `fr23_3_1_backdrop_wins_over_material`이 확인합니다. CI 실행 52033023908의 JVM과 Rust(ubuntu) 작업에서 통과했고, 그 커밋의 `renderer/`와 `compose-rust/`는 develop `4beeed855`와 같습니다. 그리기는 JVM에서만 확인했습니다.

`Material(role)`은 흐림을 디자인 시스템에 맡깁니다. Material 3는 불투명한 색을 칠하므로, 모든 플랫폼에서 Liquid Glass처럼 보여야 하는 앱의 떠 있는 막대, 위 막대, 팝오버, 시트는 그 모습을 말할 수 없습니다. 색에서 `Paint::Role`이 기본이고 `Paint::Literal`이 탈출구이듯(FR-41.2의 같은 논리), 흐림에도 역할 옆에 값으로 말하는 탈출구를 둡니다.

- **수정자 `Backdrop { blur_dp: f32, saturation: f32, tint: Paint }`**(수정자 태그 47, 16바이트 칸 하나: `f32` 둘과 `Paint` 하나). 이 노드의 모양 안에서, 이 앱이 그 노드 뒤에 그린 내용을 `blur_dp`만큼 흐리고 채도를 `saturation`배(1이면 그대로)로 바꾼 뒤 `tint`를 얹습니다. 디자인 시스템과 상관없이 같은 값입니다.
- 흐리는 대상은 14.1·23.3의 유리와 같이 **이 앱이 그린 내용**입니다. 창 뒤의 바탕 화면은 흐리지 않습니다. 같은 기록 층(Liquid Glass의 backdrop 층)을 씁니다.
- **흐리는 것은 Renderer가 그 노드와 따로 기록해 둔 내용입니다**(`[leader, 2026-11-22]`). 세 경우입니다. 같은 `Box` 안에서 그 노드보다 먼저 그려진 형제, `Scaffold`의 막대 아래에 놓인 페이지, 시트, 다이얼로그, 팝오버 아래에 놓인 창의 페이지입니다. 그 밖의 자리에 놓인 `Backdrop` 노드는 `tint`를 불투명도 1로 칠합니다(바로 아래 줄과 같은 결과). 이유: 노드는 자기를 그리는 기록 안에 있어서 자기 뒤의 모든 것을 따로 떼어 낼 수 없고, 흐릴 수 있는 것은 Renderer가 이미 별도 층으로 기록한 내용뿐입니다. 떠 있는 막대, 위 막대, 팝오버, 시트라는 이 요구사항의 쓰임은 세 경우에 모두 들어갑니다.
- **흐릴 수 없으면 `tint`만 칠합니다.** 투명도 감소가 켜졌거나(14.1의 3번) 그 렌더러가 흐림을 그릴 수 없으면, `tint`를 불투명도 1로 칠합니다. 대비는 앱이 고른 `tint`의 책임입니다. 역할 `tint`는 테마의 값이므로 대비를 지킵니다.
- 한 노드에 `Material`과 `Backdrop`이 함께 있으면 `Backdrop`이 이깁니다. 값 범위: `blur_dp`는 0 이상 유한, `saturation`은 0 이상 유한. 그 밖은 `ProtocolError`이고 그 노드는 `tint`만 칠합니다.
- **Rust API**: `Modifier::backdrop(blur_dp, saturation, tint)`. dioxus-compose의 `backdrop` 속성은 그쪽 일입니다.

수용 기준:

1. `Backdrop`이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 벡터에 덧붙고 기존 수정자 벡터는 그대로, `fr23_3_1_backdrop_round_trips`). 음수나 NaN 값은 `ProtocolError`입니다.
2. 줄무늬 위에 놓인 `Backdrop(20, 1, 반투명 흰색)` 노드의 픽셀이 Material 3을 포함한 일곱 디자인 시스템 모두에서 같고, 줄무늬가 흐려져 그 노드 안의 인접 픽셀 차이가 흐림 없는 경우보다 작습니다(`fr23_3_1_backdrop_blurs_the_same_on_every_design_system`).
3. 투명도 감소가 켜지면 같은 노드가 `tint`를 불투명하게 칠하고 흐림 층을 그리지 않습니다(`fr23_3_1_reduced_transparency_draws_the_tint_only`).
4. `Material`과 `Backdrop`이 함께 있으면 `Backdrop`의 결과와 같습니다.

### FR-24 모션 (`Draft`)

> **검증 기록(#58).** `fr24_each_design_system_answers_standard_with_its_own_length`, `fr24_a_system_asked_to_hold_still_answers_every_role_with_no_run`은 모션 역할의 해석을 확인합니다. 24.1의 종료, 중단, 모션 감소, 첫 배치, 핸들러 없음, 삭제 및 왕복 시험은 아래 기준에 적었습니다. 일곱 시스템의 실제 전환 시간과 시스템별 단일 종료 이벤트, 정상 상태 무할당은 확인하지 않았습니다.

13.7은 "애니메이션 스펙"을 뺐고 그 이유는 옳았습니다. Host가 duration과 easing을 보내면 디자인 시스템이 모션을 결정한다는 FR-14가 무너집니다. 빠져 있던 것은 값이 아니라 **말할 방법**이었습니다. 색과 간격이 역할로 말해지듯 모션도 역할로 말합니다.

- `MotionRole`: `Instant`, `Quick`, `Standard`, `Slow`, `Emphasized` 다섯입니다.
- 쓰이는 자리는 상태가 바뀌는 곳입니다. 보임과 숨김, 선택 표시의 이동, 크기 변화입니다. `Modifier::Motion(role)`이 그 노드의 변화에 어떤 곡선과 길이를 쓸지 정합니다.
- 값은 전부 디자인 시스템 표에 있습니다. Material 3의 emphasized 곡선과 Cupertino의 스프링은 같은 역할에 대한 서로 다른 답입니다.
- 접근성: 시스템이 모션 감소를 요청하면 Renderer가 모든 역할을 `Instant`로 해석합니다. Host는 관여하지 않습니다(D5).
- 수용 기준: `Motion(Standard)`을 단 노드의 보임 전환이 여섯 시스템에서 서로 다른 길이로 끝납니다. 모션 감소가 켜진 상태에서는 여섯 모두 한 프레임 안에 끝납니다. 정상 상태 할당이 없습니다.

#### 24.1 크기 모션이 끝났음을 알림 (`Done`, 이슈 #315)

> **검증 기록(#58, 2026-12-27).** 수용 기준 1부터 7은 각 기준에 적은 시험이 확인하고, 8은 `fr24_motion_finished_reports_once_with_the_final_size`가 일곱 시스템을 모두 돌며 확인합니다. CI 실행 52033023908의 JVM과 Rust(ubuntu) 작업에서 통과했고, 그 커밋의 `renderer/`와 `compose-rust/`는 develop `4beeed855`와 같습니다.

요청한 쪽: dioxus-compose의 `AnimatedVisibility`(그쪽 FR-24.1). 숨기는 자식은 높이가 다 접힌 **뒤에** 트리에서 빼야 합니다. 지금은 페이드와 슬라이드가 끝나면 자식을 빼고 그다음 높이가 접히므로, 접히는 동안 빈 자리가 보입니다. 접힘이 언제 끝나는지는 그 애니메이션을 돌리는 Renderer만 압니다.

FR-41의 `AnimationEvent`(이벤트 31)는 쓰지 않습니다. 그 이벤트는 `StartAnimation` 레코드의 `animation_id`로 주소를 정하고 크기를 싣지 않으며, `Motion` 역할의 보간에는 `animation_id`가 없기 때문입니다.

- **Rust API.** 모든 위젯 범위의 공통 핸들러에 `on_motion_finished(impl FnMut(MotionFinished) + 'static)`를 더합니다(`on_focus_gained`과 같은 자리). `MotionFinished { width_dp: f32, height_dp: f32 }`는 끝난 크기입니다. `rsx!` 경로는 `writer::event_property`에 `"motionfinished" | "onmotionfinished"`를 매핑합니다.
- **와이어.**
  - 핸들러 속성 `OnMotionFinished`, 속성 태그 193. 어느 위젯에나 붙습니다. `OnScrollChanged`(186)처럼 위젯 하나의 블록이 아니라 공용이므로 그때 마지막으로 쓰인 번호 뒤를 씁니다.
  - 이벤트 `MotionFinished`, 이벤트 태그 63. 24바이트 고정 레코드입니다. 공통 머리 16바이트(tag, record_len, node_id, handler_id) 뒤에 `width_dp: f32@16`, `height_dp: f32@20`. dp인 것은 `WindowSizeChanged`(FR-20.3)와 같습니다. 이 값은 Host가 다시 보내는 위치가 아니라 레이아웃 판단에 쓰는 크기이므로, `ScrollChanged`처럼 물리 픽셀일 이유가 없습니다.
  - 스키마 해시가 움직입니다. 핸들러를 붙이지 않은 트리의 와이어는 지금과 한 바이트도 다르지 않습니다.
- **보내는 때.**
  - `Modifier::Motion`이 있는 노드의 크기 애니메이션이 목표 크기에 **닿아 멈추면** 한 번 보냅니다. 끝난 크기를 싣습니다.
  - 도중에 목표가 바뀌어 다시 시작하면 중간 것은 보내지 않고, 마지막에 멈춘 것 하나만 보냅니다.
  - 처음 배치(애니메이션 없이 정해지는 첫 크기)와 크기가 바뀌지 않은 배치에는 보내지 않습니다.
  - **모션 감소에서도 보냅니다.** FR-24대로 역할이 `Instant`로 해석되면 크기는 한 프레임 안에 바뀌고, 이벤트도 새 크기를 처음 그리는 프레임 안에 한 번 갑니다. 그래야 Host가 이 이벤트를 기다려 자식을 빼는 흐름이 모션 감소에서 멈추지 않습니다.
  - 노드가 도중에 지워지면 보내지 않습니다. 핸들러가 노드와 함께 사라지는 기존 규칙 그대로입니다.
  - `Motion` 수정자가 없는 노드의 핸들러는 아무것도 받지 않으며 오류가 아닙니다. 수정자는 조건에 따라 붙었다 떨어질 수 있기 때문입니다.
- **Renderer.** 공유 인터프리터의 `ModifierChain.kt` 한 곳입니다(데스크톱 세 OS, iOS, Android, Web 공통).
  - 지금의 `chain.animateContentSize(theme.motion(role))`에 Compose의 안정 API인 `finishedListener: (initialValue: IntSize, targetValue: IntSize) -> Unit`를 넘깁니다. 핸들러가 붙은 노드에만 넘기고, 리스너는 핸들러가 바뀔 때 한 번 만듭니다. 붙지 않은 노드는 지금과 같은 수정자이므로 비용이 없습니다.
  - `animateContentSize`는 애니메이션이 `Finished`로 끝났을 때만 리스너를 부르고, 끊긴 애니메이션에는 부르지 않습니다. 위의 "멈춘 것 하나만" 규칙이 Compose의 동작 그대로입니다.
  - 리스너는 UI 스레드의 프레임 시계에서 불리므로, 그 자리에서 `targetValue`를 밀도로 나눠 dp로 바꾸고 이벤트 버퍼에 씁니다. 큐나 스레드 이동이 없습니다(PR-1).
- **비용.** 크기 변화 한 번에 이벤트 한 건이고, 애니메이션 프레임마다 보내지 않습니다. 정상 상태 할당이 없습니다.

수용 기준.
1. `motion(Standard)`와 `on_motion_finished`를 단 노드의 높이를 120dp에서 0으로 바꾸면, 애니메이션이 끝난 뒤 `MotionFinished`가 **정확히 한 번** `height_dp = 0.0`을 싣고 오며 애니메이션 도중에는 오지 않습니다(`fr24_motion_finished_reports_once_with_the_final_size`).
2. 도중에 목표를 120dp로 되돌리면 이벤트는 한 번, `height_dp = 120.0`으로만 옵니다(`fr24_interrupted_motion_reports_only_where_it_settles`).
3. 모션 감소가 켜진 상태에서 같은 변경의 이벤트가 새 크기를 처음 그리는 프레임 안에 한 번 옵니다(`fr24_motion_finished_arrives_under_reduced_motion`).
4. 처음 배치와 크기가 그대로인 배치에는 이벤트가 없습니다(`fr24_first_layout_sends_no_motion_finished`).
5. 핸들러가 없는 노드는 아무것도 보내지 않고, 그런 트리의 와이어와 수정자 사슬이 이 항목 전과 같습니다(`fr24_no_handler_means_no_listener`).
6. 애니메이션 도중 노드를 지우면 이벤트가 오지 않고 `ProtocolError`도 없습니다(`fr24_removed_node_sends_no_motion_finished`).
7. `MotionFinished`와 `OnMotionFinished`가 PR-4 프로토콜 벡터에서 Rust와 Kotlin 양쪽으로 같은 바이트로 왕복합니다(`fr24_motion_finished_round_trips`).
8. 일곱 디자인 시스템에서 기준 1이 성립합니다. 끝나는 시각은 시스템마다 다르고(FR-24의 기존 기준), 이벤트 수는 모두 하나입니다.

#### 24.2 자식은 제자리에 두고 컨테이너 크기만 움직이는 모션 (이슈 #1138)

요청한 쪽: Ember D59(사이드바 접힘에 대한 소유자 검토). 사이드바가 접힐 때 안의 아이콘은 움직이지 않고 폭만 바뀌어야 하며, 자식은 움직이는 경계에 잘리거나 드러나야 합니다. 지금의 `Modifier::Motion(role)`은 `animateContentSize`로 돌므로 자식을 목표 크기로 배치한 뒤 자릅니다. 그래서 폭이 줄어드는 동안 가운데 정렬된 자식이 처음부터 새 자리로 가 있습니다. 또 디자인 시스템 역할만 받고, 길이와 곡선을 직접 줄 수 없습니다. 사이드바 접힘처럼 화면의 저자가 길이와 곡선을 이미 정한 경우에는 FR-41.2와 같은 이유로 탈출구가 필요합니다. 역할이 기본이고 길이와 곡선은 탈출구라는 관계는 그대로입니다.

- **Rust API.** `Modifier::size_motion(SizeMotion)`. `SizeMotion::new(role)`이 기본값이고, `duration_ms(f32)`와 `curve(Timing)`로 길이와 곡선을 정하며, `width_only()`와 `height_only()`로 움직일 축을 고릅니다. 기본은 두 축 모두입니다. 곡선은 `StartAnimation`의 `Timing`(Linear, CubicBezier, Steps, Spring)을 그대로 씁니다. 길이만 주면 곡선은 역할의 것이고, 곡선만 주면 길이는 역할의 것입니다. 한 노드에 `motion`과 함께 달 수 있으며, 그 경우 크기는 이 수정자가 움직입니다.
- **와이어.** 수정자 `SizeMotion`, 수정자 태그 49. 값은 네 워드(`extra_words = 2`, 레코드 44바이트)입니다.
  - 첫 워드: `role: MotionRole`(아래 32비트), `duration_ms: f32`(위 32비트). NaN이면 역할의 길이입니다.
  - 둘째 워드: `timing: u32`(아래), `flags: u32`(위). `timing`의 첫 바이트는 곡선 종류로, 0이면 역할의 곡선이고 1~4는 `TimingKind`입니다. 둘째 바이트는 `Steps`의 `StepPosition`이며 다른 종류에서는 0입니다. 위 두 바이트는 0입니다. `flags`의 비트 0은 폭, 비트 1은 높이를 움직입니다. 나머지 비트는 0입니다.
  - 셋째, 넷째 워드: 곡선의 수 네 개 `curve_a..curve_d`(f32). `CubicBezier`는 `x1, y1, x2, y2`, `Spring`은 `stiffness, damping_ratio, 0, 0`, `Steps`는 `count`(정수인 f32)와 0 셋, 그 밖에는 모두 0입니다.
  - 다음은 `ProtocolError`입니다. 축이 하나도 없음, 음수나 무한대인 길이, 알 수 없는 곡선 종류, 0이 아닌 예약 비트, `StartAnimation`의 키프레임과 같은 규칙을 어긴 곡선 값(베지어의 x가 0..1 밖, 스프링 값이 양의 유한수가 아님, 정수가 아니거나 너무 작은 계단 수).
  - 스키마 해시가 움직입니다. 이 수정자가 없는 트리의 와이어는 한 바이트도 다르지 않습니다.
- **Renderer.** 공유 인터프리터의 `ModifierChain.kt` 한 곳입니다(데스크톱 세 OS, iOS, Android, Web 공통).
  - 자식은 자기 크기로 측정합니다. 움직이는 축에서는 들어오는 최대 제약 안의 목표 크기까지 자식이 원하는 만큼 받고, 애니메이션 중인 경계로 줄이지 않습니다. 컨테이너는 목표 크기를 향해 지정된 스펙으로 크기를 움직이고, 그 경계로 내용을 자릅니다.
  - 자식은 시작 쪽(왼쪽에서 오른쪽으로 읽는 화면에서는 왼쪽, 위)에 정렬합니다. 그래서 폭이 줄고 늘어나는 동안 자식의 x는 바뀌지 않습니다. 오른쪽에서 왼쪽으로 읽는 화면에서는 오른쪽 끝이 시작입니다.
  - 매 프레임 배치를 보내지 않습니다. 재생은 Renderer의 프레임 시계 위에서 끝까지 갑니다(D5).
  - 모션 감소: FR-24대로 역할이 `Instant`로 해석되고, 길이를 직접 준 경우에도 길이 0으로 끝납니다. 크기는 한 프레임 안에 바뀝니다.
  - 끝남 알림: `on_motion_finished`가 붙은 노드에는 24.1과 같은 규칙으로 `MotionFinished`를 보냅니다. 멈춘 것 하나만, 끝난 크기를 dp로 싣고, 처음 배치와 크기가 그대로인 배치에는 보내지 않으며, 모션 감소에서도 보냅니다.
- **비용.** 크기 변화 한 번에 이벤트가 많아야 한 건입니다. 정상 상태 할당이 없습니다.

수용 기준.
1. `size_motion(SizeMotion::new(Standard).width_only())`를 단 240dp 폭의 컨테이너 안, 시작에서 16dp 떨어진 24dp 아이콘이 폭을 72dp로 줄이는 애니메이션 내내 x = 16dp에 있고, 컨테이너의 폭은 그 사이 값을 지나며, 경계 밖 픽셀은 그려지지 않습니다. 늘릴 때도 같습니다(`fr24_2_size_motion_keeps_children_in_place`).
2. `duration_ms(400)`과 `curve(Linear)`를 준 노드는 디자인 시스템과 관계없이 400ms 안팎(한 프레임 이내)에 멈추고, 절반 시점의 폭이 시작과 끝의 중간에서 한 프레임 오차 안에 있습니다(`fr24_2_size_motion_takes_an_explicit_duration`).
3. `SizeMotion`이 PR-4 프로토콜 벡터에서 Rust와 Kotlin 양쪽으로 같은 바이트로 왕복하고, 위의 잘못된 값은 각각 `ProtocolError`입니다(`fr24_2_size_motion_round_trips`).
4. 모션 감소가 켜지면 길이를 준 경우를 포함해 크기가 한 프레임 안에 바뀝니다(`fr24_2_reduced_motion_makes_it_instant`).
5. `on_motion_finished`를 단 노드에서 크기 변화 한 번에 `MotionFinished`가 정확히 한 번, 끝난 크기로 옵니다. 처음 배치에는 오지 않습니다(`fr24_2_size_motion_reports_finished`).

### FR-25 Grid (`Draft`)

> **검증 기록(#58).** `fr25_a_window_grows_to_the_rows_it_touches`, `fr25_the_last_row_may_be_short`, `fr25_an_empty_window_stays_empty`는 행 범위를 확인합니다. 1,000개 그리드의 실제 스크롤, 창 크기 변경 뒤의 열과 순서, 그리고 크기 0 아이템의 경계 호출 수는 확인하지 않았습니다.

지연 그리드입니다. FR-8이 한 축을 창으로 보는 규약을 정했고, 그리드는 그 규약을 행 단위로 씁니다. 두 번째 윈도잉 프로토콜을 만들지 않습니다.

- `LazyGrid`: 열 수를 고정으로 받거나(`columns`), 최소 폭으로 받습니다(`min_column_width`). 후자는 Renderer가 자기 폭으로 열 수를 정하므로 크기 클래스와 같은 종류의 판단이고, Host는 관여하지 않습니다.
- 창 프로토콜은 FR-8 그대로입니다. 요청 단위가 아이템이 아니라 **행**이라는 것만 다릅니다. 행 하나는 열 수만큼의 아이템이고, 마지막 행은 덜 찰 수 있습니다.
- 수용 기준: 아이템 1000개짜리 그리드가 보이는 행만 만들고, 스크롤이 창을 옮기며, 창 밖 아이템의 노드는 존재하지 않습니다. 창 크기가 바뀌어 열 수가 달라지면 행 경계가 다시 계산되고 아이템 순서는 유지됩니다. 크기 0 아이템으로 채운 그리드가 경계 호출을 되풀이하지 않습니다(FR-8과 같은 회귀).

### FR-26 서식 있는 텍스트 (`Agreed`)

> **검증 기록(#638).** 편집 가능한 리치 텍스트(FR-26.1)는 JVM 렌더러의 `fr26_1_*` 시험 26개와 Rust 시험, 웹(`fr26_1_web_bold_on_a_selection_reaches_the_host`), Android(`fr26_1_android_formatting_reads_back_as_it_was_written`)로 확인했습니다. iOS 전용 시험은 없고, 굵은 구간 안의 한글 조합을 손으로 확인하는 일은 darkpyonix#141에 남았습니다. 아래 시험은 `Text`의 스팬을 검증합니다.

`Text`의 스팬 모델입니다. 위젯을 더하는 것이 아니라 `Text`가 구간마다 다른 역할을 가질 수 있게 하는 것입니다.

- `Text`에 선택적인 스팬 목록을 싣습니다. 스팬 하나는 `(시작, 길이, TypeRole?, Paint?, 굵게, 기울임, 밑줄, 취소선, 링크 핸들러 id?)`입니다. 고정 길이 레코드이고 FR-16의 바이트와 같은 방식으로 레코드 영역 뒤에 놓입니다.
- 마크다운은 **Host 쪽 편의 함수**입니다. Rust에서 마크다운을 스팬으로 바꿔 보내고, 경계에는 스팬만 건넙니다. 렌더러가 마크다운을 아는 일은 없습니다.
- 링크: 스팬이 핸들러 id를 들고 있으면 그 구간이 눌렸을 때 `Clicked`를 보냅니다. 새 이벤트 태그를 만들지 않습니다.
- **스팬은 배경 `Paint`도 싣습니다** (2026-10-03 추가, `Draft`). 구간 하나의 글자 뒤만 칠하는 것으로, diff 안에서 실제로 바뀐 단어를 강조하는 것(13.1-3의 `DiffAddedEmphasis`, `DiffRemovedEmphasis`)이 그 쓰임입니다. 줄 전체의 배경은 지금처럼 노드의 `Modifier::Background`이고, 이것은 줄 안의 일부입니다.
  - 스팬 레코드는 28바이트에서 **36바이트**가 됩니다. 글자색 `Paint` 뒤에 `background: Paint`(u64) 하나를 더하고, 0은 "배경 없음"입니다. 글자색과 배경을 한 `Paint` 자리에 플래그로 번갈아 싣는 방법은 쓰지 않습니다. 한 구간이 둘을 같이 가질 수 없게 되고, 바뀐 단어는 대개 글자색(문법 역할)과 배경(diff 강조)을 같이 가집니다.
  - 받는 값은 다른 `Paint` 자리와 같습니다. 역할이 먼저이고 리터럴은 탈출구입니다(13.1). 속성 태그는 그대로 `Spans`(64)이고, 레코드 길이가 바뀌므로 스키마 해시가 움직입니다. 레코드는 Rust 쪽(`spans.rs`)에 정의하고 Kotlin 디코더는 codegen이 생성합니다(FR-7).
  - 배경은 구간의 글자 상자를 칠하며, 줄이 바뀌는 구간은 줄마다 따로 칠합니다. 모양과 안쪽 여백은 두지 않습니다. 그것은 디자인 시스템이 정할 것이 생기면 그때 역할로 말할 일입니다.
- 수용 기준: 한 `Text` 안에서 굵은 구간과 링크 구간이 서로 다르게 그려지고, 링크 구간만 클릭을 보고합니다. 스팬 범위가 문자열 밖이거나 겹치면 프로세스를 중단하지 않고 `ProtocolError`를 보냅니다. 스팬이 없는 `Text`의 레코드 크기와 경로는 지금과 같습니다. [**증명됨**: 범위 밖, 겹침, 빈 구간, 레코드가 아닌 블롭이 `ProtocolError`가 되고 글이 그려지는 것은 `fr26_a_run_past_the_end_is_reported`, `fr26_overlapping_runs_are_reported`, `fr26_an_empty_run_is_reported`, `fr26_a_blob_that_is_not_whole_records_is_refused`, `fr26_a_bad_run_is_reported_to_the_host_and_the_text_still_draws`. 굵은 구간과 링크 구간의 그리기 및 링크 클릭은 `fr26_bold_and_link_runs_draw_differently_and_only_the_link_reports_a_click`, 스팬이 없는 `Text`는 `fr26_a_text_with_no_spans_keeps_its_record_size_and_path`가 확인합니다]
- 수용 기준(배경): 배경 `Paint::Role(DiffAddedEmphasis)`를 단 스팬 하나가 그 구간 뒤만 칠하고 나머지 글자 뒤는 칠하지 않습니다. 글자색과 배경을 같이 가진 스팬이 둘 다 그려집니다. 36바이트 스팬 레코드가 PR-4 프로토콜 벡터에 들어가 Rust와 Kotlin 양쪽에서 같은 바이트로 왕복합니다. 배경이 0인 스팬은 배경 없이 그려집니다. [**증명됨**: `fr26_a_background_paints_behind_its_own_run_and_nowhere_else`, `fr26_a_run_with_a_colour_and_a_background_draws_both`, `fr26_a_run_carries_its_colour_and_its_background_apart`, `fr26_the_runs_in_the_vector_decode_to_the_same_values`, `fr26_a_run_without_a_background_paints_nothing_behind_it`]

#### 26.1 편집할 수 있는 서식: 서식 있는 `TextField` (`Draft`, #638) [leader, 2026-11-22]

FR-26의 스팬은 `Text`만 말합니다. 메모 앱의 서식 시트(iOS 26 메모 참조)는 문서 전체가 아니라 선택한 곳에 서식을 겁니다. 문단마다 제목, 머리말, 부머리말, 본문을 고르고, 선택한 구간에 굵게, 기울임, 밑줄, 취소선과 글자색을 걸고, 글머리 기호, 대시, 번호 목록과 들여쓰기, 인용을 겁니다. 이 항목은 편집 중인 `TextField`가 그 서식을 갖게 하는 것입니다.

- **서식 구간은 Renderer가 소유합니다. 텍스트를 소유하는 것과 같은 이유입니다(D5, FR-5).** Host는 편집 중인 문서의 구간 목록을 보내지 않습니다. Host는 *선택에 대한 명령*을 보내고 *그 결과의 문서*를 듣습니다. Host가 구간을 소유하면 글자 하나를 칠 때마다 구간의 위치 조정이 Host를 왕복하고, 그것은 입력 지연을 늘립니다(NFR-9).
- **필드마다 켭니다.** 속성 `RichText`(220, Bool, `TextField`)입니다. 켜지 않은 필드는 지금과 같은 레코드와 같은 경로이고, 구간 장부도 생기지 않습니다.
- **선택에 거는 명령**: 새 명령 `FormatText`(명령 태그 42, 20바이트: 머리 4, `node_id: u32`, `op: u16`, `value: u16`, `paint: u64`)입니다. `op`은 닫힌 열거형 `FormatOp`이고 값은 `Bold=1`, `Italic=2`, `Underline=3`, `Strikethrough=4`(이 넷의 `value`는 0 끔, 1 켬, 2 뒤집기), `Color=5`(`paint`, 0은 지움), `Paragraph=6`(`value`는 문단 역할), `List=7`(`value`는 목록 종류), `Indent=8`, `Outdent=9`, `Quote=10`(뒤집기)입니다. 모르는 값은 `ProtocolError`입니다.
  - 선택이 비어 있으면 구간 명령(1에서 5)은 다음에 칠 글자의 서식을 정합니다. 메모 앱이 그렇게 합니다.
  - 문단 명령(6에서 10)은 선택이 닿는 모든 문단에 걸립니다.
  - IME 조합 중에 온 명령은 조합이 확정될 때까지 기다립니다. `SetText`가 이미 가진 규칙입니다(FR-5).
- **크기가 아니라 역할입니다.** 문단 역할 `ParagraphRole`은 `Body=1`, `Title=2`, `Heading=3`, `Subheading=4`, `Monostyled=5`이고 디자인 시스템의 `TypeRole`로 그려집니다. 목록 종류 `ListKind`는 `None=0`, `Bulleted=1`, `Dashed=2`, `Numbered=3`이고, 표시는 디자인 시스템이 그립니다. 인용도 디자인 시스템이 그립니다. 들여쓰기 단계는 0에서 8입니다.
- **Host가 듣는 것**:
  - 이벤트 `TextFormatAtSelection`(이벤트 태그 68, 핸들러 속성 `OnTextFormat` 221): 선택의 서식 상태입니다. 굵게, 기울임, 밑줄, 취소선을 각각 2비트(전부, 섞임, 없음)로 담은 `u32`, 글자색 `Paint`, 문단 역할, 목록 종류, 들여쓰기, 인용입니다. 선택이나 그 서식이 바뀔 때, 한 프레임에 많아야 한 번 보냅니다. 서식 시트의 토글이 이것으로 켜지고 꺼집니다.
  - 이벤트 `RichTextChanged`(이벤트 태그 69, 핸들러 속성 `OnRichTextChanged` 222): 텍스트와 구간 레코드와 문단 레코드입니다. `TextChanged`와 같이 디바운스하고, `TextChanged`도 지금처럼 따로 옵니다. 저장할 사본이 이것입니다.
- **저장한 문서 불러오기**: 명령 `SetRichText`(명령 태그 43, `node_id`, 텍스트, 구간 레코드)입니다. `SetText`와 같은 규칙(조합이 끝나기를 기다림, 준 선택을 지킴)입니다.
- **레코드**(PR-4 고정 배치, FR-16의 바이트처럼 레코드 영역 뒤): 글자 구간 24바이트 `(start: u32, len: u32, flags: u32, paint: u64, reserved: u32)`, 문단 16바이트 `(start: u32, role: u16, list: u16, indent: u16, quote: u16, reserved: u32)`입니다. 범위 밖이거나 겹치는 구간은 `ProtocolError`이고 필드는 자기 텍스트를 지킵니다.
- **Host API**: `TextField!(rich = true, on_format = ..., on_rich_change = ...)`, 선택에 거는 `format_text(node, Format::Bold(Toggle::Flip))` 같은 호출, 그리고 `RichDocument`와 그 `to_markdown()`, `from_markdown()`입니다. 마크다운은 FR-26처럼 Host 쪽의 저장 형식 도우미이고, 경계에는 레코드만 건넙니다.
- **그리기**: 안정 Compose API만 씁니다(NFR-6). `BasicTextField(TextFieldValue)`에 Renderer가 들고 있는 구간 목록을 편집마다 옮기고, `VisualTransformation`으로 서식을 그립니다. 목록 표시와 인용 막대는 레이아웃을 읽어 문단 뒤에 그리므로 오프셋 대응은 그대로입니다. 데스크톱, iOS, Android, Web이 같은 인터프리터를 씁니다.

수용 기준:

1. 선택에 굵게를 켜면 그 구간만 굵게 그려집니다. 그 안에서 친 글자는 굵고, 바로 뒤에 이어 친 글자도 그 서식을 잇습니다. 선택 없이 켜면 다음에 칠 글자만 굵습니다.
2. 굵은 구간 안의 한글 조합은 굵게 확정되고, 서식 명령이 조합을 끊지 않습니다(명령은 확정을 기다립니다).
3. 문단 역할과 목록 종류는 선택이 닿는 모든 문단에 걸립니다. 번호 목록은 문단을 넣으면 번호를 다시 매깁니다. 들여쓰기와 내어쓰기는 0에서 8 사이에 머뭅니다.
4. 굵은 글자와 보통 글자에 걸친 선택에서 `TextFormatAtSelection`은 굵게를 섞임으로 알립니다.
5. `RichTextChanged`의 구간을 `SetRichText`로 되돌리면 같은 그림이 됩니다. 지원하는 범위의 마크다운이 왕복합니다.
6. 레코드가 PR-4 벡터로 양쪽에서 같은 바이트로 왕복하고, 잘못된 구간은 `ProtocolError`입니다.
7. `rich`가 없는 필드의 레코드와 경계 호출 수는 이 변경 전과 같습니다.
8. `samples/notepad`가 서식 시트(제목, 머리말, 부머리말, 본문, B/I/U/S, 글자색, 목록 세 종류, 들여쓰기와 내어쓰기, 인용)로 선택에 서식을 걸고, 저장한 뒤 다시 열면 같은 서식입니다.

### FR-27 파일 드래그 앤 드롭 (`Draft`)

> **검증 기록(#58).** `fr27_two_paths_arrive_as_one_event`, `fr27_files_let_go_where_no_target_is_reach_nothing`, `fr27_an_unreadable_path_is_dropped_and_the_rest_arrive`로 각 동작을 확인했습니다. Windows 이벤트 경로는 `fr27_windows_window_file_events_reach_the_target_under_them`이 확인합니다. 세 데스크톱에서 실제 파일을 떨어뜨리는 확인은 남았습니다.

창에 파일을 떨어뜨리는 것입니다. 포인터 드래그 자체는 FR-18이고 이것과 별개입니다.

- 이벤트 셋입니다. 파일이 노드 위에 들어왔다는 것, 떨어졌다는 것, 떨어지지 않고 떠났다는 것입니다. 떨어진 이벤트는 경로 목록을 싣습니다.
- **떠남(이슈 #1119).** 이벤트 `FilesLeft`(이벤트 태그 72, 머리 16바이트뿐)와 핸들러 속성 `OnFilesLeft`(속성 태그 230)이고, Rust에서는 `FileDropTarget`의 `on_files_left`입니다. 이 노드에 들어온 파일이 떨어지지 않고 노드를 떠날 때 한 번 갑니다. 다른 노드나 빈 자리로 옮겨 가거나, 창 밖으로 나가거나, 드래그가 취소된 경우입니다. 노드 위에 떨어지면 `FilesDropped`가 가고 `FilesLeft`는 가지 않습니다. 모든 `FilesEntered` 뒤에는 `FilesLeft`나 `FilesDropped` 중 정확히 하나가 따릅니다.
- 경로는 문자열이므로 PR-4의 문자열 규약을 그대로 씁니다. 새 전달 수단을 만들지 않습니다.
- 플랫폼: 데스크톱 셋입니다. iOS와 Android에는 창에 파일을 떨어뜨리는 개념이 없으므로 이벤트가 발생하지 않고, Host 코드는 그대로 둡니다(FR-18의 호버와 같은 규칙).
- 수용 기준: 데스크톱에서 파일 두 개를 떨어뜨리면 경로 두 개가 한 이벤트로 도착합니다. 받을 준비가 없는 노드 위에서는 이벤트가 발생하지 않습니다. 경로에 UTF-8이 아닌 바이트가 있으면 그 파일을 버리고 나머지를 전달하며, 프로세스를 중단하지 않습니다.
- 떠남의 수용 기준: 들어왔다가 떠나면 `FilesLeft`가 한 번 갑니다(`fr27_files_that_leave_without_a_drop_report_left`). 들어왔다가 떨어지면 `FilesLeft`는 가지 않습니다(`fr27_a_drop_sends_no_left`). 노드 A에서 노드 B로 옮겨 가면 `FilesLeft(A)` 뒤에 `FilesEntered(B)`가 갑니다(`fr27_moving_between_targets_leaves_the_first`).

### FR-28 노드 크기 관찰 (`Draft`)

> **검증 기록(#58).** `fr28_an_observed_node_reports_both_classes_in_one_event`, `fr28_first_measurement_always_reports`, `fr28_every_dp_node_reports_a_resize_inside_one_class`, `fr28_every_dp_coalesces_measurements_within_a_frame` 및 `fr28_every_dp_off_by_default_keeps_the_record_bytes`를 확인했습니다. 미구독 트리의 경계 호출 수, 기본 모드에서 같은 클래스 안의 변화 억제, 노드 삭제 뒤 구독 해제는 별도 확인이 남았습니다.

FR-20은 창의 크기를 답합니다. 이것은 특정 노드의 크기를 답합니다. 컨테이너 질의(container query)에 해당하는 것으로, 창이 아니라 자기가 놓인 자리에 맞춰 모습을 바꾸는 컴포넌트가 이것을 씁니다.

- **구독한 노드만 비용을 냅니다.** `Modifier::ObserveSize`가 붙은 노드에만 측정 구독이 붙습니다. 아무도 구독하지 않은 트리는 지금과 한 바이트도 다르지 않아야 하고, 그것이 이 요구사항의 첫 번째 수용 기준입니다.
- 이벤트는 FR-20이 만든 것을 그대로 씁니다. `node_id`가 0이면 창이고, 아니면 그 노드입니다. 두 번째 전달 수단을 만들지 않습니다.
- 크기 클래스도 같은 규칙으로 계산해 실어 보냅니다. 노드에게도 "좁다"와 "넓다"는 창에서와 같은 뜻이고, 폭 클래스와 높이 클래스가 FR-20.3의 한 레코드에 같이 실립니다.
- `Modifier::ObserveSize { token }`이 모디파이어 목록의 태그 16으로 들어갑니다. `token`은 앱이 그 노드를 부르는 이름이고, 핸들러 id가 아닙니다. Renderer는 그 노드가 클래스를 넘을 때 `node_id`를 싣고 `handler_id`는 0으로 보냅니다. Host는 `node_id`로 그 노드의 토큰을 찾아 크기를 알립니다. 노드 하나에 구독은 하나이므로 `node_id`만으로 충분합니다. 노드가 트리에서 사라지면 Host가 토큰도 함께 지우고, 그 뒤에 온 크기 이벤트는 아무것도 바꾸지 않습니다. 구독을 따로 지우는 절차는 없습니다. [leader 승인] (darkpyonix leader, 2026-12-27, #58)
- 보내는 시점의 규칙은 FR-20.4와 같습니다. 노드마다 마지막으로 보낸 폭 클래스와 높이 클래스를 하나씩 들고 비교하며, 시작값은 창과 같이 `Compact`입니다. 처음 측정은 클래스와 관계없이 늘 한 번 보냅니다(이슈 #538). 노드가 놓인 자리의 크기를 처음부터 알아야 하는 앱(dioxus-compose의 HTML 페이지)이 그 보고로 첫 배치를 정합니다. 그 뒤로는 마지막으로 보낸 클래스와 비교합니다.
- 구독하지 않은 노드는 모디파이어 목록에 이 항목이 없으므로, 측정 콜백도 마지막 클래스를 담을 자리도 생기지 않습니다.
- **크기 변화도 받는 노드**(이슈 #538): `Modifier::ObserveSize { token, every_dp: bool }`로 옵트인하면 같은 클래스 안에서도 폭이나 높이를 정수 dp로 반올림한 값이 바뀔 때마다 이벤트를 보냅니다(FR-20.8과 같은 반올림 규칙입니다). 한 프레임에 여러 번 바뀌어도 마지막 크기로 한 번만 보냅니다. 기본값은 `false`이고, 끈 노드의 동작은 지금과 같습니다. 수정자 와이어가 바뀌므로 스키마 해시가 움직입니다. 수용 기준: `every_dp` 노드를 520dp에서 580dp로 넓히면 같은 클래스 안에서도 마지막 크기로 한 번 보고합니다(fr28_every_dp_node_reports_a_resize_inside_one_class). 처음 측정은 어느 노드든 한 번 보고합니다(fr28_first_measurement_always_reports).
- 수용 기준: 구독이 하나도 없는 트리의 프레임당 경계 호출 수가 FR-20만 있을 때와 같습니다. 구독한 노드의 폭이 클래스 경계를 넘으면 이벤트가 한 번 오고, 같은 클래스 안에서 바뀌는 동안에는 오지 않습니다. 노드가 트리에서 사라지면 구독도 사라집니다.
- **토큰으로 노드 찾기**(이슈 #1117): 컴포지션을 감싸는 런타임(dioxus-compose의 `DioxusView`)은 컴포저블이 `observe_size`에 준 토큰으로 그 노드를 찾아 자기 트리를 그 아래에 씁니다. `Recomposer::observed_nodes()`는 `ObserveSize`가 붙은 노드를 `(node_id, token)`으로 모두 node_id 순서대로 돌려주고, 트리에서 사라진 노드는 그 프레임 뒤로 돌려주지 않습니다. 약속은 셋입니다. 컴포저블은 그 노드 아래에 어느 재구성에서도 자식을 내지 않습니다(컴포지션의 `Insert`와 `Move` 위치는 자기 자식만 세기 때문입니다). 다른 쪽은 컴포지션이 할당하지 않는 노드 id만 씁니다. 컴포지션이 노드를 지우면 렌더러가 그 아래 남의 트리도 함께 지우고 따로 알리지 않으므로, 다른 쪽은 `observed_nodes()`에서 노드가 빠진 것으로 알아챕니다. 수용 기준: 토큰을 준 노드가 `observed_nodes()`에 그 토큰과 함께 나오고, 노드가 컴포지션에서 빠진 뒤에는 나오지 않습니다(fr28_observed_nodes_name_the_node_a_token_is_on).

#### 28.1 노드의 폭 경계 (`Agreed`, 이슈 #967, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

분할 화면의 패널이나 카드처럼 창 전체가 아니라 자기가 놓인 노드의 폭 경계에 맞춰 배치를 바꿔야 하는 컴포넌트가 있습니다. `remember_node_size()`의 `measured().width_dp`를 직접 비교하면 그 composable은 `observe_size_every_dp` 보고가 올 때마다 다시 실행되므로, 경계를 넘을 때만 다시 실행되는 노드 단위 함수를 둡니다(FR-20.10 `current_window_breakpoint`의 노드 짝입니다).

- **API**: `current_node_breakpoint(size: NodeSize, breakpoints: &[f32]) -> usize`. `remember_node_size()`가 돌려준 `NodeSize`와 폭 경계(dp) 목록을 받아 현재 노드 폭이 속한 구간 번호를 돌려줍니다. `compose_rust::runtime`에 `remember_node_size()`와 나란히 있습니다.
- **구간 규칙**: FR-20.10과 같습니다. 번호는 `width_dp >= b`인 경계 `b`의 개수입니다. 폭이 경계와 같으면 그 경계 위의 구간입니다. `[300, 600, 900]`에서 0dp와 299.9dp는 0, 300dp와 599.9dp는 1, 600dp와 899.9dp는 2, 900dp는 3입니다.
- **목록 다루기**: 목록을 정렬하거나 중복을 줄이지 않고 주어진 대로 셉니다(번호가 개수이므로 순서는 결과를 바꾸지 않습니다). 유한하지 않은 값(NaN, 무한대)과 0 이하의 값은 세지 않습니다. 그런 값이 있거나 목록이 엄격한 오름차순이 아니면 패닉 없이 계산하고, 디버그 빌드에서만 그 호출 자리에서 처음 쓸 때, 그리고 노드의 폭이나 목록이 바뀔 때 다시 경고합니다. 빈 목록은 늘 0입니다.
- **측정 전**: Renderer가 아직 아무것도 보고하지 않은 노드의 폭은 0dp이므로 번호는 0입니다. 0 이하의 경계를 세지 않는 것이 이 성질을 지킵니다.
- **다시 실행**: `remember_node_size()`는 핸들을 돌려줄 때 크기 상태를 읽지 않고, `.measured()`나 `.is_compact()` 등 크기를 실제로 읽는 메서드에서만 읽습니다. `current_node_breakpoint`는 호출 자리마다 기억한 파생 상태(`derived_state_of`) 안에서 그 노드의 폭을 읽고, composable은 그 구간 번호만 읽습니다. 따라서 이 함수를 부른 composable은 **구간 번호가 바뀔 때만** 다시 실행되며, 같은 구간 안의 `every_dp` 크기 보고로는 다시 실행되지 않습니다. 두 패널이 각자 `remember_node_size()`를 쓰면 한 패널의 크기 보고는 다른 패널을 다시 실행하지 않습니다. 같은 호출 자리에 다른 `NodeSize`나 다른 경계 목록을 넘기면 새 입력으로 다시 계산합니다.
- **`observe_size_every_dp`는 켜지 않습니다**: 클래스 경계가 아닌 곳에서 번호가 바뀌려면 노드가 `Modifier.observe_size_every_dp(size.token())`로 같은 클래스 안의 크기 변화도 받도록 옵트인해야 합니다. 이 함수가 대신 켜지 않습니다. 기본 `Modifier.observe_size(size.token())`만 붙은 노드에서는 첫 측정과 클래스 전환 보고가 올 때만 번호가 갱신됩니다.
- 와이어, 스키마, Renderer는 바뀌지 않습니다. Host 함수 하나입니다.

수용 기준:

1. `observe_size_every_dp`가 붙은 노드에 `current_node_breakpoint(size, &[300.0, 600.0, 900.0])`를 읽으면, 폭 0/299.9/300/599.9/600/899.9/900dp와 다시 줄어드는 보고에서 0/0/1/1/2/2/3 및 역순으로 바뀝니다(`fr28_node_breakpoint_follows_node_width_across_resizes`).
2. 같은 구간 안의 연속 보고(320 -> 350 -> 450 -> 599dp) 동안 읽는 composable은 추가로 다시 실행되지 않고, 600dp 경계를 넘으면 정확히 한 번 다시 실행됩니다(`fr28_node_breakpoint_recomposes_only_when_bucket_changes`).
3. 0, 음수, NaN, 양/음의 무한대가 섞인 목록은 유한한 양수만 세며 패닉하지 않고, 빈 목록은 어느 폭에서나 0입니다(`fr28_node_breakpoint_ignores_non_positive_and_non_finite_breakpoints`).
4. 분할 배치의 두 패널이 각자 `remember_node_size()`와 `current_node_breakpoint`를 쓸 때, 한 패널의 크기 변화는 다른 패널을 다시 실행하지 않습니다(`fr28_node_breakpoint_works_independently_for_two_panes`).

### FR-29 창 뒤를 비추는 재질 (`Draft`)

> **검증 기록(#58).** `fr29_a_window_made_of_chrome_lets_its_backdrop_through`, `fr29_a_window_that_did_not_ask_is_painted_as_before`는 그리기 경로를 확인합니다. `fr29_light_theme_asks_the_window_for_aqua`, `fr29_dark_theme_asks_the_window_for_dark_aqua`, `fr29_follow_system_leaves_the_window_on_the_system`은 창에 요청할 모양을 확인합니다. 실제 창 뒤 배경을 바꾼 두 장의 캡처, 재질이 없는 창에 `NSVisualEffectView`가 없는지, Windows와 Linux의 대체 그리기는 확인이 남았습니다.

14.1-2가 "우리가 그릴 수 없는 것"으로 분류했던 것입니다. macOS에서 창 뒤의 시스템 배경을 비추는 재질이고, `NSVisualEffectView`가 그립니다.

- 우리가 `NSApplication`을 직접 만들므로(INTENT D9-macOS) 그 뷰를 창의 콘텐츠 뷰 아래에 둘 수 있습니다. Compose 표면은 그 위에 투명하게 올라갑니다.
- 켜지는 조건은 FR-23.3의 `Material(Chrome)`이 창의 배경에 쓰였을 때입니다. 새 속성을 만들지 않습니다.
- Windows와 Linux는 각자의 답이 있을 때까지 FR-23.3의 흐림으로 남습니다. 창 뒤를 비추지 못하는 것과 흐리지 못하는 것은 다른 이야기이고, 뒤쪽은 이미 할 수 있습니다.
- 14.1의 규칙은 그대로입니다. 이것이 켜졌을 때에만 "창 뒤를 비춘다"고 말할 수 있고, 켜지지 않은 환경에서 그렇게 주장하지 않습니다.
- 수용 기준: macOS에서 이 재질을 쓴 창이 뒤에 있는 창을 실제로 비춥니다(스크린샷을 데스크톱 배경만 바꿔 두 번 찍어 픽셀이 달라지는 것으로 확인합니다). 재질을 쓰지 않은 창은 지금과 같은 경로로 뜨고 `NSVisualEffectView`가 만들어지지 않습니다. 이 기능이 없는 플랫폼에서 같은 선언이 흐림으로 그려집니다.
- 수용 기준: 창의 모양(appearance)은 테마가 정한 명암(`ColorScheme`)을 따르고, 그래서 재질도 그 명암으로 그려집니다. `Light`이면 시스템이 어두워도 밝은 모양이고(`fr29_light_theme_on_a_dark_system_draws_a_light_material`), `Dark`이면 시스템이 밝아도 어두운 모양입니다(`fr29_dark_theme_on_a_light_system_draws_a_dark_material`). `FollowSystem`이면 창이 자기 모양을 갖지 않으므로 시스템 명암이 바뀌는 대로 바로 따라갑니다(`fr14_follow_system_tracks_the_system_live`). 테마의 명암과 시스템이 다를 때 반투명한 크롬이 반대 명암의 재질 위에 놓여 화면이 회색으로 뜨는 일을 막기 위한 기준입니다.

### FR-30 플랫폼 고유 동작 표면과 제목 배치 (`Agreed`, 진행 중, 이슈 #57, #79)

> **현황.** 30.1 동작 키(속성 태그 75, #57)와 30.2 막대 제목(#79, #1412)을 구현했으며 30.2는 `BarTitleTest`, `MultiWindowTest`, `GraalVmSingleWindowTest`, `MacosMultiWindowTest`의 `fr30_2_*`로 검증합니다. CI 녹색 실행 ID 확인 후 `Done`으로 전환합니다.
>
> **1.0 작업(소유자, 2026-11-21).** 30.2는 1.0에 들어갑니다(이슈 #79).

적응형 애플리케이션은 디자인 시스템의 이름을 묻지 않고 자기가 놓는 것이 무엇인지 말합니다.
렌더러의 `ComponentRules`가 그 뜻을 현재 디자인 시스템의 모양과 배치로 바꿉니다.

#### 30.1 조밀한 동작 키

계산기처럼 조밀한 격자 안에서 반복되는 버튼은 보통 버튼과 별개의 **동작 키**입니다. 같은
격자 선언을 macOS는 원으로, Windows 11은 작은 반경의 서로 붙은 직사각형으로, Deepin은
더 큰 반경과 간격을 가진 직사각형으로 그립니다. `ShapeRole::Full`은 Windows에서도 캡슐을
만드므로 이 차이를 말할 수 없고, 애플리케이션이 디자인 시스템을 검사해 모서리를 고르면
FR-14의 계층을 거꾸로 세우게 됩니다.

- `Button`은 선택적인 `kind`를 받고 값은 `ButtonKind::Standard`와 `ButtonKind::ActionKey`입니다.
  기본값은 `Standard`이며 기존 버튼의 모양을 바꾸지 않습니다. `ActionKey`는 색이나 중요도를
  말하지 않고, 조밀한 동작 격자에 놓인 키라는 정체만 말합니다. 채움과 강조는 기존
  `ButtonVariant`가 계속 답합니다.
- 와이어 열거형 태그는 `Standard=1, ActionKey=2`이고, 속성은 18.1.1이 제스처로 예약한
  블록(67에서 74) 뒤의 추가 전용 태그 `ButtonKind=75`를 씁니다. 기존 태그는 움직이지
  않습니다.
- `ComponentRules`의 일곱 구현이 모두 동작 키의 모양을 직접 답합니다. Host는 반경이나
  `ShapeRole`을 보내지 않습니다. Cupertino와 Liquid Glass는 원, Fluent 2는 Windows 11의
  작은 반경, Deepin은 그보다 큰 반경을 답하며 Material 3 Expressive, GNOME 50, Breeze도
  각자의 참조 어휘로 답합니다.

수용 기준:

1. 같은 크기의 `ButtonKind::ActionKey` 선언을 Cupertino와 Fluent 2로 그리면 Cupertino의
   모서리 반경은 짧은 변의 절반이고 Fluent 2의 반경은 그보다 작습니다.
2. 같은 선언을 Fluent 2와 Deepin으로 그리면 Deepin의 모서리 반경이 더 큽니다.
3. 일곱 디자인 시스템 모두 `ActionKey`에 명시적인 답을 가지며, `Standard` 버튼의 기존
   모양은 그대로입니다.
4. 계산기 키패드는 디자인 시스템 이름이나 모서리 값을 검사하지 않고 모든 키를
   `ActionKey`로 선언합니다.

#### 30.2 창 제목과 막대 제목

`TopAppBar`의 제목은 어느 플랫폼, 어느 디자인 시스템에서든 막대가 그립니다 ([leader 승인] (darkpyonix leader, 2026-12-28, #1412)).
macOS도 같습니다. 신호등 버튼이 놓인 줄이 곧 막대이고, 그 줄에 시스템 제목은 그려지지 않으므로(19.1)
막대가 제목을 그리지 않으면 창 어디에도 제목이 없습니다.

창 버튼은 다릅니다. 창 버튼의 모양과 자리는 디자인 시스템이 아니라 플랫폼이 정합니다
([leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md), 19.5).

- 막대는 `titleAlignment`에 따라 앞쪽 또는 가운데에 제목을 놓습니다. 막대의 다른 자식의 자리는
  바뀌지 않습니다. `Weight`를 받은 여백은 가운데 제목의 막대에서도 뒤의 동작을 끝으로 밉니다.
- `Chrome::System` 창에서는 시스템이 창 제목을 자기 타이틀바에 그리고, 막대는 그 아래에서 자기 제목을
  그립니다.
- **제목은 창에도 갑니다.** 창 제목은 애플리케이션이 선언한 창의 `title`입니다. 선언하지 않았으면
  창의 내용을 여는 `TopAppBar`의 제목이 창 제목이 되고, 그 제목이 바뀌면 따라 바뀝니다. 그래서
  시스템 제목을 그리지 않는 창도 Mission Control과 창 목록에 이름이 나옵니다. 창이 여럿이면 창마다 자기
  내용의 막대를 봅니다.

수용 기준:

1. 캡션 높이가 있는 `TopAppBar(title)`를 macOS, Windows, Linux에서 그리면 막대에 제목이 하나 있습니다.
   Cupertino, Liquid Glass, Fluent 2 어느 쪽을 골라도 같습니다.
2. macOS의 기본 창과 `FullSize` 창은 시스템 제목을 감추고, `Chrome::System` 창은 감추지 않습니다.
3. 캡션 높이가 0인 Cupertino 화면에서도 제목이 막대에 나타납니다.
4. GNOME과 Material 3의 기존 가운데 및 앞쪽 제목 정렬 측정이 그대로 통과합니다.
5. 제목을 선언하지 않은 창의 제목이 그 창의 막대 제목이고, 막대 제목이 바뀌면 따라 바뀝니다.
   제목을 선언한 창은 선언한 제목을 지킵니다. macOS에서는 실제 `NSWindow`의 `title`이 그 값입니다.

#### 30.3 막대에 다 들어가지 않는 동작 (`Done`, 이슈 #639) 소유자의 위임을 받은 리더의 결정입니다.

`TopAppBar`의 동작이 막대에 다 들어가지 않으면, 들어가지 않는 동작은 막대가 직접 그리는
"더 보기" 메뉴로 옮겨 갑니다. 지금은 막대의 자식이 Compose `Row`에 놓이고, `Row`는 앞의
자식에게 먼저 폭을 줍니다. 그래서 뒤쪽 동작이 폭 0으로 눌리거나 잘리고, 그 동작에 닿을
방법이 없습니다. 420dp의 macOS 창에서 notepad의 막대가 "File"을 빈 알약으로 그리고 "Format"과
"Save"를 아예 그리지 않았습니다. 동작 하나를 조용히 잃는 막대는 애플리케이션이 쓴 것을 그리지
않은 것입니다.

- **뒤쪽 동작이 무엇인지.** 막대의 자식 중 맨 끝에서부터 이어지는 `Button`과 `Menu` 노드의
  연속이 뒤쪽 동작입니다. `Weight` 수정자가 있는 자식과, `Button`도 `Menu`도 아닌 자식이 그
  연속을 끊습니다. 그 앞의 자식(뒤로 버튼, 막대 안의 `Text`, 가중치를 받은 여백, 애플리케이션이
  넣은 `Row`나 `Box`)과 `title` 속성의 제목은 앞쪽 내용이며 지금처럼 자리를 지킵니다.
- **우선순위는 선언 순서입니다.** 스키마에는 동작의 우선순위를 말하는 속성이 없고, 이 항목도
  그것을 더하지 않습니다. 먼저 선언한 동작이 가장 오래 막대에 남고, 폭이 줄면 마지막에 선언한
  동작부터 메뉴로 갑니다. 메뉴 안의 순서도 선언 순서입니다. 끝까지 남겨야 하는 동작은 먼저
  씁니다.
- **막대는 동작을 자르지 않습니다.** 각 동작은 자기 고유 폭으로 잽니다. 앞쪽 내용이 쓰고 남은
  폭에 고유 폭 그대로 들어가는 앞부분만 막대에 그리고, 나머지는 빠짐없이 메뉴에 넣습니다.
  막대 위의 동작은 폭이 0이거나 잘린 채 그려지지 않습니다. [leader, 2026-11-23]: 이 문장은 넘칠 수 없는
  동작(FR-33.2)이 막대에 들어가는 동안 성립합니다. 그보다 좁으면 FR-33.2대로 제목이 먼저 줄어듭니다.
- **넘침 버튼.** 넘친 동작이 하나라도 있을 때에만 막대에 남은 동작들 뒤에 넘침 버튼 하나가
  섭니다. 그림은 디자인 시스템의 `IconRole::More`이고, 모양은 그 디자인 시스템의 글자 없는
  `Text` 버튼과 같습니다. 접근성 이름은 "More actions"입니다. 넘침 버튼의 폭도
  남은 폭 안에서 셉니다.
- **메뉴는 `Menu`의 팝업과 같습니다.** 넘침 버튼을 누르면 그 아래에 메뉴가 열리고, 모양과
  자리 규칙은 `Menu`의 팝업과 같습니다(FR-15.2.3). 넘친 동작은 메뉴 안에서 같은 노드로 그려지며,
  고르면 그 노드 자신의 `Clicked`가 그 노드의 id와 핸들러로 갑니다. 한 노드는 한 번에 한 곳(막대
  또는 메뉴)에만 그려집니다. 항목을 고르면 메뉴가 닫힙니다. 넘친 것이 `Menu`이면 그 앵커를 눌러도
  막대의 메뉴는 닫히지 않습니다. 그 `Menu`가 자기 팝업을 열어야 하기 때문입니다.
  [leader, 2026-11-23]: 넘침 메뉴는 항목 메뉴이므로 OS 메뉴를 쓰는 플랫폼에서는 OS 메뉴로 뜨며,
  넘친 동작이 항목이 되는 방법, 그리고 넘치지 않는 동작(내용 슬롯을 가진 동작)은 FR-33.2가 정합니다.
- **모든 막대 경로에서 같습니다.** 띠로 그리는 막대(창 캡션을 겸하는 막대 포함, FR-19.2),
  제목을 창 가운데 두는 막대(FR-15.2의 제목 정렬), 떠 있는 캡슐로 그리는 막대(Liquid Glass)가
  모두 이 규칙을 따릅니다. 떠 있는 막대에서 넘침 버튼은 바로 앞의 일반 동작과 같은 캡슐에
  들어갑니다. 인터프리터는 데스크톱, iOS, Android, 웹이 같은 파일이므로 플랫폼마다 따로 두지
  않습니다.
- **와이어는 바뀌지 않습니다.** 무엇이 넘쳤는지는 폭에 달린 Renderer의 상태이고(D5), Host는
  그것을 알 필요가 없습니다. 경계 진입점, 위젯 태그, 속성 태그, 이벤트 태그가 모두 그대로입니다.

수용 기준:

1. 동작 다섯 개를 단 막대를 좁은 폭으로 그리면 마지막에 선언한 동작들이 막대에 없고 넘침
   버튼이 있으며, 넘침 버튼을 누르면 그 동작들이 선언 순서대로 메뉴에 나옵니다. 막대에 남은
   동작은 모두 막대 안에 온전히 그려지고 폭이 0인 것이 없습니다
   (`fr30_3_at_a_narrow_width_the_last_actions_are_in_the_overflow_menu`).
2. 메뉴의 동작을 누르면 그 노드의 `Clicked`가 그 노드의 id와 핸들러로 한 번 가고, 메뉴가
   닫힙니다(`fr30_3_an_overflowed_action_is_still_invokable`).
3. 같은 막대를 넓은 폭으로 그리면 모든 동작이 막대에 있고 넘침 버튼이 없습니다
   (`fr30_3_nothing_overflows_when_there_is_room`).
4. 폭을 단계적으로 줄이면 막대에 남는 동작은 늘 선언 순서의 앞부분입니다
   (`fr30_3_the_first_declared_actions_stay_in_the_bar_longest`). [leader, 2026-11-23]: 이 기준은 넘칠 수
   있는 동작들 사이에서 셉니다. 내용 슬롯을 가진 동작은 OS 메뉴의 항목이 될 수 없으므로 넘칠 수 없기
   때문입니다(FR-33.2).
5. 앞쪽 내용(뒤로 버튼과 제목)은 좁은 폭에서도 막대에 그대로 있습니다
   (`fr30_3_leading_content_keeps_its_place`).
6. 넘침 버튼의 접근성 이름이 "More actions"입니다
   (`fr30_3_the_overflow_button_has_an_accessible_name`).
7. 1과 3이 창 캡션을 겸하는 막대(캡션 높이와 창 버튼 폭이 있는 창), GNOME의 가운데 제목 막대,
   Liquid Glass의 떠 있는 막대에서도 성립합니다
   (`fr30_3_every_bar_path_overflows_the_same_way`).

### FR-31 Scaffold (`Draft`)

화면의 뼈대를 앱이 조립하지 않고 이름으로 맡깁니다. Material 3의 `Scaffold`와 같은 모양입니다. 앱은 슬롯을 채우고, 그 슬롯이 이 플랫폼에서 무엇이 되는지와 이 창 너비에서 어떻게 접히는지는 Renderer가 정합니다.

지금은 그 뼈대가 없어서 샘플이 자기 손으로 짭니다. 계산기는 어느 플랫폼에서든 Windows 11 계산기의 구조(햄버거, 제목, 히스토리 버튼, 메모리 줄)를 그리고, macOS 참조에는 그중 아무것도 없습니다. 디자인 시스템은 색과 모양만 바꾸므로 여기에 닿지 못합니다. FR-21.2가 `Navigation` 하나를 막대·레일·서랍으로 갈라 놓은 것과 같은 일을 창 크롬 전체에 대해 하는 것이 이 항목입니다.

#### 31.1 모양

```rust
rsx! {
    Scaffold {
        top_bar: rsx! { TopAppBar { title: "Standard" } },
        bottom_bar: rsx! { Navigation { /* ... */ } },
        floating_action: rsx! { Button { /* ... */ } },
        // 남은 자식이 본문입니다.
        Column { /* ... */ }
    }
}
```

- **슬롯은 `Element` 속성입니다.** `Scaffold`는 Rust 컴포넌트이고, 각 슬롯을 슬롯 이름이 붙은 자식으로 펼쳐 내보냅니다. 앱이 쓰는 문장은 Material의 것과 같고, 와이어에는 어느 자식이 어느 슬롯인지가 명시됩니다. 자식의 순서로 추측하지 않습니다.
- **본문은 인셋을 받습니다.** Material이 `content`에 `PaddingValues`를 넘기는 자리이고, 여기서는 Renderer가 창 캡션, 시스템 바, 그리고 바가 차지한 자리를 합쳐 본문에 적용합니다. 앱은 그 숫자를 보지 않습니다.
- **비어 있는 슬롯은 없는 것입니다.** 바를 주지 않은 화면은 바가 없는 화면이며, 빈 띠가 남지 않습니다.

#### 31.2 Renderer가 정하는 것

같은 선언에서 갈라지는 것들입니다. 이 목록이 곧 Scaffold가 존재하는 이유입니다.

- `top_bar`가 창의 캡션이 되는지, 시스템 타이틀바 아래의 앱 바가 되는지, 아니면 macOS처럼 신호등과 한 줄을 이루는지(FR-19.2).
- 제목이 보이는지, 어디에 정렬되는지, 큰 제목으로 확대되는지.
- `bottom_bar`가 하단 막대인지 레일인지 서랍인지(FR-21.2가 이미 정한 규칙을 그대로 씁니다).
- `floating_action`이 떠 있는 버튼인지, 툴바 안의 동작인지, 메뉴로 접히는지.
- 크기 클래스마다 이 셋이 어떻게 바뀌는지(FR-20).

#### 31.3 수용 기준

1. 슬롯만 채운 같은 `rsx!` 트리가 Material 3, Liquid Glass, Fluent에서 각 플랫폼의 관습대로 다른 뼈대로 그려집니다.
2. 같은 트리가 Compact, Medium, Expanded에서 FR-21.2가 정한 대로 다른 뼈대로 그려집니다.
3. 본문이 받는 인셋에 캡션과 시스템 바와 바의 높이가 모두 반영되어, 어느 조합에서도 본문이 가려지지 않습니다.
4. 슬롯을 비워 둔 화면에 빈 띠가 남지 않습니다.
5. 샘플 네 개(`calculator`, `todo`, `notepad`, `chat`)가 자기 손으로 짜던 뼈대를 버리고 이것을 씁니다.

**아직 답하지 않은 것이 하나 있습니다.** 계산기의 참조 셋은 뼈대만이 아니라 키 구성도 다릅니다(Apple은 `AC`와 메모리 줄 없음, Windows는 `C`와 메모리 줄). Scaffold는 뼈대까지 답하고 본문의 내용에는 답하지 않으므로, 그 차이를 앱이 디자인 시스템을 읽어 갈라 쓸 수 있게 할지는 별개의 결정으로 남습니다.

### FR-32 Host가 해석된 디자인 시스템을 읽습니다 (`Draft`)

`Theme::adaptive`는 어느 디자인 시스템이 쓰일지를 Renderer가 정하게 합니다(FR-14.3). 그 답을 Host는 알 수 없습니다. 색과 모양은 역할이 해결하므로 대부분의 화면은 알 필요가 없지만, **구조가 다른 경우가 있습니다.**

계산기가 그 경우입니다. 참조 셋이 스타일이 아니라 내용에서 갈립니다. Apple 계산기에는 메모리 줄이 없고 지우기 키가 `AC`이며 첫 줄이 `⌫ AC % ÷`입니다. Windows 계산기에는 `MC MR M+ M− MS M▾` 줄이 있고 지우기 키가 `C`이며 첫 줄이 `C ⌫ % ÷`입니다. 역할로는 여기까지 갈 수 없습니다. 2026-09-24에 창을 참조 비율(380×620)로 좁히자 메모리 줄이 두 줄로 깨졌는데, 그 줄은 Apple 화면에 있어서는 안 되는 줄입니다.

**`WindowSizeChanged`와 같은 모양으로 전달합니다.** Renderer가 테마를 해석한 뒤 한 번, 그리고 해석 결과가 바뀔 때만 보냅니다. 프레임마다 보내지 않습니다.

```rust
let design = use_design_system();
if design.is_apple() {
    // AC, 메모리 줄 없음
} else {
    // C, 메모리 줄
}
```

- 값은 해석된 `DesignSystem` 하나입니다. 명암은 이미 역할이 해결하므로 싣지 않습니다.
- **이것은 앱이 디자인 시스템을 고르는 경로가 아닙니다.** 고르는 것은 `Theme::unified`이고, 이것은 정해진 답을 읽는 것입니다. 읽고 나서 색을 직접 칠하는 것은 FR-14가 이미 금지합니다.
- **쓸 자리는 좁습니다.** 벤더가 같은 일을 서로 다른 화면으로 만들어 두었고 역할로 옮길 수 없을 때만입니다. 색, 모양, 간격, 타입은 전부 역할이 답하므로 이 문을 쓸 이유가 없습니다.

#### 32.1 수용 기준

1. `Theme::adaptive`로 실행한 화면에서 `use_design_system()`이 Renderer가 실제로 고른 시스템을 돌려줍니다.
2. `Theme::unified(X)`로 실행하면 `X`를 돌려줍니다.
3. 값이 바뀌지 않는 동안 이벤트가 추가로 오지 않습니다.
4. 계산기가 Apple 계열에서 메모리 줄 없이 `AC`로, Fluent에서 메모리 줄과 `C`로 그려집니다.

### FR-33 텍스트 선택 (`Draft`)

읽는 글을 끌어서 고르고 복사하는 것입니다. 입력란 안의 선택은 FR-5의 `TextField`가 이미 합니다. 이것은 입력란이 아닌 `Text`, 특히 여러 개의 `Text`로 이루어진 한 덩어리의 글(대화 메시지 하나: 문단, 목록, 코드 블록)을 한 번에 고르는 일입니다.

- **선택 영역은 컨테이너 하나입니다.** `SelectionContainer` 안에 있는 `Text`들은 하나의 선택 영역이 되어, 끌면 여러 `Text`에 걸쳐 고를 수 있습니다. 밖에 있는 `Text`는 고를 수 없습니다. 기본값이 "고를 수 없음"인 이유는, 버튼 라벨과 탐색 항목까지 끌어서 골라지는 화면은 앱이 아니라 문서처럼 보이기 때문입니다. Compose의 `SelectionContainer`와 같은 이름, 같은 뜻입니다.
- **선택 상태는 Renderer가 소유합니다(D5).** 스크롤 위치, 포커스와 같은 부류입니다. 고르는 동안 Host로 이벤트를 보내지 않고, Host가 선택 범위를 읽거나 정하는 경로도 두지 않습니다.
- **복사는 Renderer가 플랫폼 클립보드에 직접 합니다.** 단축키(macOS의 Command C, 다른 플랫폼의 Control C)와 우클릭 메뉴(시스템 메뉴)로 합니다. 복사한 글자가 경계를 넘지 않습니다.
- 여러 `Text`에 걸친 선택을 복사하면, 블록 사이에 줄바꿈을 넣어 이어 붙입니다. 가로 스크롤(`ScrollRow`) 안의 코드 블록도 선택 영역에 들어갑니다.
- 선택 영역 안에 있는 버튼, 체크박스 같은 컨트롤은 선택되지 않고 지금처럼 눌립니다.
- 모바일은 길게 눌러 고르고 시스템의 복사 메뉴를 씁니다. 데스크톱과 같은 위젯, 같은 선언입니다.
- 위젯 태그 41. 속성은 없습니다. 위젯은 Rust 스키마(`schema.rs`)에 정의하고 Kotlin 쪽은 codegen이 생성합니다(FR-7).

수용 기준:
1. `SelectionContainer` 안의 `Text` 세 개(문단, 목록 항목, `ScrollRow` 안의 코드)를 한 번 끌어서 고르고 복사하면, 클립보드에 세 글이 줄바꿈으로 이어져 들어갑니다.
2. 밖에 있는 `Text`는 끌어도 골라지지 않습니다.
3. 고르는 동안과 복사할 때 Host로 가는 이벤트가 없습니다.
4. 선택 영역 안의 `Text` 하나의 내용이 바뀌는 재구성(스트리밍으로 마지막 메시지가 길어지는 경우)에서, 바뀌지 않은 다른 `Text`의 선택은 유지됩니다.
5. 선택 영역 안의 버튼은 눌리고, 선택에 들어가지 않습니다.
6. 데스크톱 셋에서 단축키와 우클릭 메뉴 양쪽으로 복사됩니다. 모바일의 길게 누르기는 수동 확인입니다(§6과 같은 방식으로 기록).

#### 33.1 우클릭 메뉴: 기본은 OS 메뉴, 앱이 덮어쓰면 그것 하나

> [user] 2026-10-05 결정(리더 전달): 기본값은 OS 네이티브 메뉴이고, 앱이 표준 확장점으로 덮어쓰면 네이티브 메뉴 없이 그것만 보여 줍니다.

- **기본값은 그 OS의 메뉴입니다.** macOS는 `NSMenu`, Windows는 Win32 팝업 메뉴(`TrackPopupMenuEx`)입니다. OS 메뉴를 쓰면 macOS의 서비스와 찾아보기 같은 시스템 항목과 그 플랫폼의 모양이 그대로 따라옵니다. **[leader, 2026-11-22]** 소유자의 2025-10-05 원칙은 기본 OS 네이티브 메뉴이지만, Linux(X11)에는 툴킷 없는 표준 OS 팝업 메뉴가 없으므로 데스크톱 메뉴 경로가 생기기 전까지 디자인 시스템이 그린 메뉴를 기본값으로 쓰며 다른 OS와 같은 항목과 사용 가능 상태를 유지합니다. **[leader, 2026-11-23]** 백엔드별로 적으면 이렇습니다. 지금 Linux 창은 둘이고 둘 다 X11입니다. Kotlin/Native 경로는 포크의 X11 창 모듈(`extended/window/native/linux`, cinterop은 `x11.def`뿐)이고, GraalVM 경로는 `renderer/desktop/src/X11Window.kt`입니다. Wayland 세션에서는 둘 다 XWayland로 돕니다. 어느 쪽에도 OS 팝업 메뉴 서비스가 없으므로 텍스트 메뉴는 두 백엔드 모두 디자인 시스템이 그린 메뉴입니다. 이 판단과, OS 팝업 메뉴를 가진 백엔드가 생겼을 때의 규칙은 33.2와 같습니다.
- **붙여넣기(Paste) 사용 가능 상태는 클립보드를 따릅니다([leader, 2026-11-22]).** 클립보드에 텍스트가 있을 때만 붙여넣기 항목이 활성화되고, 비어 있거나 텍스트가 아니면 비활성화됩니다.
- **`Menu`와 닫힌 `Dropdown`의 팝업은 33.2를 따릅니다([leader, 2026-11-23], 2026-11-22의 "디자인 시스템이 그린 팝업을 유지"를 대신합니다).** 항목만 담은 메뉴는 macOS, Windows, Android, iOS에서 OS 메뉴로 뜹니다. 맞춤 행(Ember의 모델·브랜치 선택기 등)처럼 임의 내용을 담는 팝업은 `Popover`(FR-77)로 쓰고, 디자인 시스템이 그리며 메뉴 키보드(화살표 순환, Home/End, Enter, Escape, 키보드 포커스 표시)를 제공합니다. Linux의 지금 백엔드에서는 `Menu`와 `Dropdown`도 디자인 시스템이 그립니다.
- **새 API를 만들지 않습니다.** Compose의 표준 확장점인 `LocalContextMenuRepresentation`과 `LocalTextContextMenu`의 기본값을 OS 메뉴 구현으로 바꿔 제공합니다.
- **앱이 덮어쓰면 그것 하나만 뜹니다.** 앱이 `CompositionLocalProvider`로 `ContextMenuRepresentation`이나 `TextContextMenu`를 직접 정하면(자체 디자인의 메뉴), OS 메뉴는 띄우지 않고 앱이 정한 것만 보여 줍니다.
- **메뉴는 어느 경우에도 하나입니다.** OS 메뉴와 Compose 메뉴가 함께 뜨는 일은 없습니다.
- **항목은 두 방식에 똑같이 들어갑니다.** `ContextMenuDataProvider`로 더한 항목과 텍스트의 잘라내기, 복사, 붙여넣기, 전체 선택이 OS 메뉴와 Compose 메뉴에 같은 순서와 같은 사용 가능 상태로 들어갑니다.
- 이 구현은 포크(`compose-multiplatform-core-extended`)의 창 공통 로직에 두고, GraalVM 경로와 Kotlin/Native 경로가 같은 결과를 내는지 일치 시험으로 확인합니다.

수용 기준:
1. 기본 상태에서 입력란과 `SelectionContainer` 안의 글자를 우클릭하면 OS 메뉴 하나가 뜹니다. macOS는 화면 캡처로 `NSMenu`임을 확인합니다.
2. 앱이 `LocalContextMenuRepresentation`이나 `LocalTextContextMenu`를 덮어쓴 샘플에서는 앱이 정한 메뉴 하나만 뜨고 OS 메뉴는 뜨지 않습니다. 화면 캡처로 확인합니다.
3. 두 경우 모두 우클릭 한 번에 메뉴 요청이 정확히 하나입니다. 메뉴 요청 수를 세는 시험으로 확인합니다.
4. `ContextMenuDataProvider` 항목과 텍스트 항목(잘라내기, 복사, 붙여넣기, 전체 선택)이 두 방식에서 같은 순서와 같은 사용 가능 상태입니다. 항목 목록을 비교하는 시험으로 확인합니다.
5. 같은 장면에서 GraalVM 경로와 Kotlin/Native 경로가 같은 항목과 같은 메뉴 종류를 냅니다(일치 시험).
6. 실제 OS 메뉴의 모양과 시스템 항목(서비스, 찾아보기)은 기기에서 손으로 확인합니다.
7. Linux(X11) 기본 텍스트 메뉴는 다른 OS와 같은 항목과 사용 가능 상태로 디자인 시스템 메뉴를 냅니다(시험 이름 `fr33_1_linux_drawn_text_menu_matches_items_and_enabled_state`).
8. 클립보드가 비어 있으면 붙여넣기 항목이 비활성화되고, 클립보드에 텍스트가 있으면 활성화됩니다(시험 이름 `fr33_1_paste_enabled_state_follows_clipboard`).
9. 디자인 시스템이 그리는 경로(OS 메뉴가 없는 백엔드, 33.2)의 `Menu`와 `Dropdown` 팝업은 디자인 시스템 팝업으로 그려지며 메뉴 키보드(화살표 순환, Home/End, Enter, Escape)를 가집니다(시험 이름 `fr33_1_menu_and_dropdown_popups_use_design_system_popup`). [leader, 2026-11-23]: OS 창 없이 도는 이 시험은 그리는 경로를 지킵니다. OS 메뉴로 뜨는 플랫폼의 것은 33.2의 기준이 확인합니다.

#### 33.2 항목 메뉴는 OS 메뉴로 뜹니다 (`Agreed`, 이슈 #19)

> [leader, 2026-11-23] 이슈 #19의 결정입니다. 소유자 2026-09-25: "메뉴같은거 전부 네이티브로 뜨게 해줘. 컴포즈가 그린건 별로야." 33.1이 텍스트 우클릭 메뉴에 대해 정한 것을 앱이 선언하는 메뉴로 넓힙니다. 모바일은 소유자 2026-11-23: "모바일까지 1.0". Android와 iOS의 항목 메뉴도 1.0에서 OS 메뉴이고, 웹은 그린 메뉴입니다.

- **규칙.** 항목으로만 이루어진 팝업(이 항목에서 "항목 메뉴")은 macOS에서 `NSMenu`, Windows에서 Win32 팝업 메뉴(`TrackPopupMenuEx`), Android에서 `android.widget.PopupMenu`, iOS에서 `UIMenu`로 뜹니다. 대상은 `Menu`(Compose의 `DropdownMenu`에 해당, FR-15.2.3), 닫힌 `Dropdown`(`Select`, FR-64)이 여는 선택지 목록, 30.3의 넘침 메뉴, 그리고 33.1의 우클릭 메뉴입니다. 모바일의 텍스트 선택 메뉴는 FR-33대로 시스템의 메뉴이며 바뀌지 않습니다.
- **항목 어휘.** 항목 하나는 글자, 단축키 표시, 사용 가능 여부, 체크 표시, 선택적 아이콘을 가집니다. 그 밖의 항목은 구분선과 하위 메뉴(항목 메뉴 하나를 담은 항목) 둘뿐입니다. 단축키 표시는 글자일 뿐이어서 메뉴가 키를 등록하지 않으며, 키는 지금처럼 앱이 처리합니다. 아이콘은 `IconRole`이고 Renderer가 디자인 시스템의 그림을 OS 메뉴의 그림으로 넘깁니다. 오늘의 `MenuItem`에서 `text`, `enabled`, `selected`(체크 표시), `icon`이 어휘에 들어가고 `Separator`가 구분선입니다. 단축키 표시와 하위 메뉴는 아직 API에 없습니다. `MenuItem`의 `color`와 `modifier`는 어휘가 아니므로 OS 메뉴에서는 쓰이지 않습니다. 색이나 꾸밈이 필요한 메뉴는 `Popover`로 씁니다. 지금 샘플(chat, notepad, todo)의 `Menu`는 `MenuItem` 대신 `Button` 행과 `Divider`를 담으므로, 구현 PR이 `MenuItem`과 `Separator`로 옮깁니다.
- **플랫폼이 못 싣는 어휘.** OS 메뉴는 그 플랫폼이 가진 것만 보여 주고 나머지는 버립니다. `color`와 같은 규칙입니다. 확실한 것은 이렇습니다. Android `PopupMenu`는 아이콘을 `setForceShowIcon`(API 29 이상)으로만 보이고, 체크 표시는 체크 가능한 항목으로 싣고, 구분선은 따로 없어서 그룹 경계의 구분선(`setGroupDividerEnabled`, API 28 이상)으로 싣습니다. iOS `UIMenu`는 상태(체크), 그림, 비활성, 하위 메뉴를 싣고 구분선은 인라인 하위 메뉴로 묶어 냅니다. 글자로 된 단축키 표시를 넣을 자리는 없습니다. Android의 단축키 표시, 그리고 각 API 수준 아래에서의 동작은 구현 PR이 확인해 여기에 적습니다.
- **종류는 API가 말합니다.** 항목 메뉴는 `Menu`와 닫힌 `Dropdown`이고, 임의 내용을 담는 팝업은 `Popover`(FR-77)입니다. 내용을 보고 종류를 고르지 않습니다. 그래서 OS 메뉴를 쓰는 플랫폼에서 항목 메뉴가 몰래 그린 메뉴로 바뀌는 일이 없고, `Popover`는 `Role::Menu`를 가졌더라도 OS 메뉴가 되지 않습니다. `Menu`의 내용이나 닫힌 `Dropdown`의 선택지에 항목이 아닌 노드가 오면 Renderer는 그린 메뉴로 대신하지 않고 `ProtocolError`(NFR-7)를 보냅니다. Rust API가 이 제한을 어떤 형태로 드러낼지(항목만 받는 범위 등)는 구현 PR이 정합니다.
- **스키마.** 단축키 표시, 하위 메뉴, 그리고 와이어에서 항목을 `Button`과 구별하는 표지(오늘 `MenuItem`은 `Variant=Text`인 `Button` 노드입니다)는 새 스키마가 필요합니다. 태그 예약은 구현 PR이 추가 전용으로 합니다.
- **OS가 하는 것.** 키보드 탐색(화살표, 글자로 찾기, Enter, Escape), 접근성(메뉴와 메뉴 항목으로 노출), OS 표준 항목의 글자와 시스템 언어(33.1의 잘라내기, 복사, 붙여넣기, 전체 선택, macOS의 서비스와 찾아보기), 화면 가장자리에서의 배치, 닫힘(바깥 누름, Escape, 창 전환)입니다. FR-64와 FR-77의 메뉴 키보드는 그린 메뉴의 규칙이며 OS 메뉴에는 쓰지 않습니다. 메뉴가 여는 기준 위치는 FR-64대로 앵커의 아래쪽 가장자리입니다.
- **앱의 것.** 앱이 준 항목의 글자, 그리고 고른 결과입니다. 항목을 고르면 오늘과 같은 이벤트가 같은 핸들러로 갑니다(`MenuItem`은 그 노드의 `Clicked`, `Dropdown`은 `ValueChanged`). 고르지 않고 닫히면 `Menu`의 `OnDismiss`가 한 번 갑니다. 메뉴가 떠 있는 동안 Host로 가는 다른 이벤트는 없습니다.
- **30.3의 넘침 메뉴는 항목 메뉴입니다.** OS 메뉴를 쓰는 곳에서는 OS 메뉴로 뜹니다. 30.3의 넘친 동작은 `Button`이거나 `Menu`입니다. `Text`를 가진 `Button`은 항목 하나가 됩니다. 그 글자, `Icon`, `Enabled`를 싣고, 고르면 그 노드 자신의 `Clicked`가 그 노드의 id와 핸들러로 갑니다(30.3과 같음). 넘친 `Menu`는 그 `Menu`의 항목을 담은 하위 메뉴가 되고, 이름은 앵커 `Button`의 글자입니다. [leader, 2026-11-23] 나머지 두 경우는 이렇습니다.
  - **글자 없는 동작.** 아이콘만 있는 `Button`, 또는 앵커가 그런 `Menu`는 그 노드의 접근성 이름(`AccessibleName` 속성, Rust의 `accessible_name`)을 항목의 글자로 씁니다. 글자도 접근성 이름도 없는 동작이 넘치게 되면 Renderer는 `ProtocolError`(NFR-7)를 보냅니다. 그린 메뉴로 대신하지 않고, 빈 항목도 만들지 않습니다. 막대에 들어가 있는 동안에는 아무것도 보내지 않습니다. chat 샘플의 아이콘만 있는 앵커는 접근성 이름이 없으므로 구현 PR이 붙입니다.
  - **내용 슬롯(FR-66)을 가진 동작.** 항목이 될 수 없으므로 넘치지 않고 막대에 남습니다. 30.3의 "마지막에 선언한 동작부터 메뉴로 간다"는 넘칠 수 있는 동작에만 셉니다. 폭이 줄면 넘칠 수 있는 동작이 마지막 것부터 메뉴로 가고, 내용 슬롯을 가진 동작은 그보다 늦게 선언되었어도 자리를 지킵니다. 그래서 그런 동작이 있는 막대에서는 30.3의 기준 4("막대에 남는 동작은 늘 선언 순서의 앞부분")가 넘칠 수 있는 동작들 사이에서만 성립합니다. 막대가 넘칠 수 없는 동작조차 다 담지 못할 만큼 좁으면, 제목이 먼저 자리를 내줍니다. 제목은 말줄임표로 잘리며 아무것도 남지 않을 때까지 줄어들고, 그 다음에야 넘칠 수 없는 동작이 `Row`의 다른 자식처럼 줄어듭니다. 30.3의 "막대 위의 동작은 폭이 0이거나 잘린 채 그려지지 않는다"는 넘칠 수 없는 동작이 막대에 들어가는 동안 성립합니다.

| 플랫폼 | 항목 메뉴 | 까닭 |
|---|---|---|
| macOS | `NSMenu` | 결정 그대로입니다. |
| Windows | `TrackPopupMenuEx` | 결정 그대로입니다. 텍스트 메뉴는 이미 포크의 Win32 창이 띄웁니다(`dxc_native_set_edit_menu`). |
| Linux, Kotlin/Native(X11) | 디자인 시스템이 그린 메뉴 | 툴킷 없는 X11 창에는 OS 팝업 메뉴 서비스가 없습니다. |
| Linux, GraalVM(X11) | 디자인 시스템이 그린 메뉴 | 같은 X11 창이므로 같은 까닭입니다. |
| Linux, Wayland 세션 | 위 두 경로가 XWayland로 돕니다 | 직접 Wayland 창은 없습니다. Wayland의 `xdg_popup`도 앱이 그리는 표면일 뿐 메뉴 서비스가 아닙니다. |
| Android | `android.widget.PopupMenu` | 소유자 2026-11-23. Activity의 Compose 호스트 뷰(`LocalView`) 위, 앵커 자리에 놓은 뷰를 기준으로 엽니다. |
| iOS | `UIMenu` | 소유자 2026-11-23. 앵커에서 코드로 여는 표시 방법은 구현 PR이 정해 여기에 적습니다. 후보는 `UIEditMenuInteraction`(iOS 16 이상, 위치를 주어 코드로 엽니다)과 앵커 위에 놓은 `UIButton`의 `showsMenuAsPrimaryAction`(사용자의 누름으로 열립니다)입니다. |
| 웹 | 디자인 시스템이 그린 메뉴 | 브라우저에는 페이지가 코드로 여는 OS 팝업 메뉴가 없습니다. |

- **Linux의 규칙.** DBusMenu(`com.canonical.AppMenu.Registrar`)는 전역 메뉴 막대이지 팝업 메뉴가 아니므로 OS 팝업 메뉴로 치지 않습니다. OS 팝업 메뉴를 주는 Linux 창 백엔드(툴킷 위에 선 창)가 생기면, 그 백엔드에서는 항목 메뉴가 OS 메뉴로 뜨고 이 표와 33.1에 그 백엔드의 행을 더합니다. 그린 메뉴인 백엔드도 항목, 순서, 사용 가능 상태는 OS 메뉴와 같습니다.
- **창 쪽 코드는 포크에 둡니다.** OS 메뉴를 띄우는 창 코드(macOS의 `NSMenu`, Windows의 `TrackPopupMenuEx`, GraalVM과 Kotlin/Native 두 경로)는 `compose-multiplatform-core-extended`의 `extended` 브랜치에 두고 이 저장소는 고정 커밋을 옮깁니다. 이 저장소에는 항목을 넘기고 고른 번호를 받는 Renderer의 연결 코드만 둡니다. 포크 규칙은 데스크톱 창 코드의 것이므로, Android와 iOS의 메뉴 표시 코드는 지금의 플랫폼 연결 코드 옆(`renderer/android/src/bridge/`, `renderer/ios/src/`)에 둡니다.

수용 기준(시험 이름은 구현 PR이 붙입니다):
1. 글자, 단축키 표시, 비활성, 체크, 아이콘을 가진 항목과 구분선, 하위 메뉴를 담은 `Menu`를 열면, 창에 넘겨지는 OS 메뉴 항목 목록이 선언 순서와 상태 그대로이고 Compose 팝업은 만들어지지 않습니다. 가짜 창으로 항목 목록을 비교하는 Renderer 시험입니다.
2. 그 가짜 OS 메뉴에서 항목 하나를 고르면 그 항목의 `Clicked`가 그린 메뉴에서와 같은 노드 id와 핸들러로 한 번 가고, 고르지 않고 닫으면 `OnDismiss`가 한 번 갑니다. 자동 시험입니다.
3. 닫힌 `Dropdown`의 선택지 목록이 선택지마다 항목 하나, 지금 고른 선택지에 체크로 OS 메뉴에 넘겨지고, 고르면 `ValueChanged`가 한 번 갑니다. 자동 시험입니다.
4. `Role::Menu`를 가진 `Popover`는 OS 메뉴를 쓰는 플랫폼의 설정에서도 OS 메뉴를 열지 않고 그린 팝업을 엽니다. 자동 시험입니다.
5. 항목이 아닌 노드를 내용에 가진 `Menu`는 `ProtocolError`를 보내고 그린 메뉴로 대신하지 않습니다. 자동 시험입니다.
6. 같은 `Menu`에서 GraalVM 경로와 Kotlin/Native 경로가 macOS와 Windows 각각 같은 항목 목록을 냅니다(일치 시험).
7. Linux의 두 X11 백엔드에서 `Menu`는 그린 메뉴로 뜨고, 항목, 순서, 사용 가능 상태가 1의 목록과 같습니다. 자동 시험입니다.
8. 손 확인(macOS): `Menu`가 `NSMenu`로 뜨는 것을 화면 캡처와 손쉬운 사용 검사기로 보고, 화살표, 글자로 찾기, Escape, VoiceOver 읽기를 확인합니다. 시스템 언어를 한국어로 두면 33.1의 표준 항목이 한국어로 나옵니다.
9. 손 확인(Windows): `Menu`가 Win32 팝업 메뉴로 뜨는 것을 화면 캡처로 보고, 키보드와 Narrator 읽기를 확인합니다. CI의 Windows 작업에서 캡처합니다.
10. Android와 iOS 각각에서, 가짜 표시기로 1부터 5까지와 같은 항목 목록, 이벤트, 종류 규칙을 확인합니다. 플랫폼이 못 싣는 어휘는 버려지고 나머지는 같은 순서와 상태입니다. 자동 시험입니다.
11. 넘친 동작이 있는 `TopAppBar`에서 넘침 버튼을 누르면 창에(모바일은 표시기에) 넘겨지는 항목 목록이 넘친 동작의 선언 순서, 글자, 아이콘, 사용 가능 상태 그대로이고, 넘친 `Menu`는 하위 메뉴입니다. 항목 하나를 고르면 그 동작 노드의 `Clicked`가 한 번 갑니다. 자동 시험입니다.
12. 손 확인(Android): 기기나 에뮬레이터에서 `Menu`가 `PopupMenu`로 뜨는 것을 화면 캡처로 보고 TalkBack 읽기를 확인합니다.
13. 손 확인(iOS): 기기나 시뮬레이터에서 `Menu`가 `UIMenu`로 뜨는 것을 화면 캡처로 보고 VoiceOver 읽기를 확인합니다.
14. 아이콘만 있고 접근성 이름을 가진 `Button` 동작이 넘치면, 그 항목의 글자가 접근성 이름과 같습니다. 자동 시험입니다.
15. 글자도 접근성 이름도 없는 동작은 넘치게 되는 폭에서 `ProtocolError`를 한 번 보내고 항목을 만들지 않으며, 막대에 들어가는 폭에서는 아무것도 보내지 않습니다. 자동 시험입니다.
16. 내용 슬롯을 가진 동작 뒤에 일반 동작이 선언된 막대를 좁히면, 일반 동작은 메뉴로 가고 내용 슬롯을 가진 동작은 막대에 남습니다. 자동 시험입니다.
17. 제목과 내용 슬롯을 가진 동작이 있는 막대를 그 동작의 폭보다 좁게 그리면, 제목이 말줄임표로 잘려 줄어들고 그 동작은 제 폭을 지킵니다. 제목이 다 사라진 뒤에야 그 동작이 줄어듭니다. 자동 시험이며 시험 이름은 구현 PR이 붙입니다.

### FR-36 OS 알림 (`Draft`)

창 밖에서 사용자를 부르는 것입니다. 요청한 앱(Ember)에서는 "세션이 끝났습니다"와 "승인을 기다리고 있습니다" 둘이고, 둘 다 사용자가 다른 창에 가 있을 때 의미가 있습니다. 그 플랫폼의 알림으로 나와야 합니다. macOS 알림 센터(`UNUserNotificationCenter`), Windows 토스트(앱 알림), Linux 데스크톱 알림(`org.freedesktop.Notifications`), iOS(`UNUserNotificationCenter`), Android(`NotificationManager`), 그리고 브라우저(Web Notifications API)입니다.

**FR-21.4의 일시 메시지와 다른 것입니다.** 일시 메시지는 창 안에서, 사용자가 방금 한 조작에 대해 몇 초 동안 말합니다. 알림은 창 밖에서, 사용자가 하지 않은 일(작업이 끝남, 무엇이 기다림)에 대해 사용자가 치울 때까지 남습니다. 수명도 주인도 다르므로 하나로 합치지 않습니다.

#### 36.1 누가 보내는가

- **Host가 명령 레코드로 보냅니다. 위젯이 아닙니다.** 알림은 트리의 어디에도 자리가 없고, 그것을 낸 컴포넌트가 사라진 뒤에도 남습니다. 노드로 만들면 Host가 "알림이 떠 있음"이라는 노드를 들고 있어야 하는데, 그 노드가 언제 사라져야 하는지는 사용자가 알림 센터에서 무엇을 했는지에 달려 있고 Host는 그것을 모릅니다. 21.4가 일시 메시지를 노드로 만들지 않은 이유와 같습니다.
- **Host는 플랫폼 API를 부르지 않습니다. 알림을 띄우는 것은 Renderer입니다.** 플랫폼은 Renderer가 소유합니다(D4, D5). Host가 `UNUserNotificationCenter`나 D-Bus를 직접 부르면, 플랫폼마다 Rust 쪽 바인딩이 생기고(손으로 쓴 FFI, C3에 걸립니다), 알림을 누른 사건이 Renderer를 거치지 않고 다른 스레드에서 Host로 들어오는 두 번째 입구가 생깁니다(PR-1, PR-3). 권한 요청 대화상자도 창을 가진 쪽이 띄워야 합니다.
- **워커에서도 보낼 수 있습니다.** 세션이 끝났다는 것은 워커가 먼저 아는 사실입니다(PR-3). Host API는 `Send`인 손잡이(`NotificationSender`)를 주고, 그 손잡이로 보낸 알림은 Host 안의 대기열에 들어간 뒤 Host가 내부에서 프레임을 요청해 다음 `render_frame` 배치에 실립니다. 사용자 코드는 경계 함수를 부르지 않으며(PR-3), 이 대기열은 Host 안의 것이지 경계 위의 큐가 아닙니다(PR-1). UI 스레드의 컴포넌트와 이벤트 핸들러에서는 `Message`처럼 바로 보냅니다.

```rust
Notification::new("세션이 끝났습니다")
    .body("refactor-parser: 테스트 214개 통과")
    .key(format!("session/{id}"))
    .channel("세션")
    .presentation(Presentation::WhenInactive)
    .post();
```

#### 36.2 알림 하나가 싣는 것

- `title`, `body`(문자열). 앱의 이름과 아이콘은 싣지 않습니다. 플랫폼이 앱의 번들 정보에서 붙이고, 그것은 창의 아이콘과 같은 출처입니다(FR-19.3, FR-22.6).
- **`key`(문자열)는 앱이 정하는 이름입니다.** 같은 `key`로 다시 보내면 앞의 알림을 바꿉니다. 세션 하나의 상태가 바뀔 때마다 알림이 쌓이지 않고 하나가 갱신됩니다. 누른 사건도 이 `key`로 돌아옵니다(36.3). 빈 `key`는 Renderer가 알림마다 새 이름을 붙이는 것이고, 그 알림은 바꾸거나 거둘 수 없습니다.
- **`WithdrawNotification(key)`로 거둡니다.** 승인 요청을 사용자가 창 안에서 이미 처리했다면 알림 센터에 남은 "승인을 기다리고 있습니다"는 거짓말이 됩니다. 거두는 길이 없으면 앱은 그 거짓말을 지울 수 없습니다.
- **동작 버튼은 둘까지입니다**(`action_1`, `action_2`, 라벨 문자열, 비우면 없음). 플랫폼 다섯이 모두 알림의 동작 버튼을 지원하지만 그 수가 다르고(Windows는 다섯, Android는 셋, macOS는 펼쳐야 보임), 둘이면 어디서나 같은 모양으로 들어갑니다. 버튼을 누른 사건은 그 번호를 싣고 돌아옵니다.
- **`importance`는 `Normal=1`, `Urgent=2`인 닫힌 열거형입니다.** 실제 효과(소리, Android 채널의 중요도, 방해 금지 중 표시 여부)는 Renderer가 플랫폼별로 정합니다. `MessageDuration`(21.4)과 같은 이유로, Host가 소리 파일이나 우선순위 숫자를 보내는 길을 두지 않습니다. 요청한 앱에서는 "승인 대기"가 `Urgent`, "세션 끝남"이 `Normal`입니다.
- **`channel`(문자열)은 사용자가 알림을 종류별로 끌 수 있게 하는 묶음입니다.** Android 8 이상은 알림마다 채널이 필수이고, 채널의 이름은 사용자가 설정에서 보는 글자이므로 앱의 언어로 앱이 정해야 합니다. Renderer는 처음 보는 채널 이름에 대해 채널을 만듭니다. 비우면 앱 이름의 기본 채널입니다. 채널 개념이 없는 플랫폼은 이 값을 무시합니다(Linux에는 `category` 힌트로 넘깁니다).
- **`presentation`은 `Always=1`, `WhenInactive=2`입니다.** `WhenInactive`는 앱의 창이 활성(포커스를 가진 상태)이면 Renderer가 알림을 띄우지 않고 버리는 것입니다. 창이 활성인지는 Renderer의 상태이고(D5), Host가 이것을 판단하려면 포커스 이벤트를 매번 받아야 합니다. "사용자가 보고 있으면 부르지 않는다"는 판단을 그 상태를 가진 쪽에 둡니다.

#### 36.3 사용자가 누르면

- **누른 사건은 Host 앞으로 가는 이벤트입니다.** 새 이벤트 `NotificationActivated`(이벤트 태그 24)이고, `node_id = 0`, `handler_id = 0`이며, 페이로드는 `key`(문자열)와 `action: u32`(본문을 눌렀으면 0, 동작 버튼이면 1 또는 2)입니다. `DesignSystemResolved`(21)처럼 노드가 아니라 Host 자신에게 오는 사건이라 핸들러 조회를 거치지 않습니다.
- **핸들러 id가 아니라 `key`인 이유**: 알림은 몇 시간, 몇 날 동안 알림 센터에 남습니다. 그 사이 알림을 낸 컴포넌트는 사라지고, 콜백은 그 스코프와 함께 사라집니다. 21.4의 일시 메시지는 줄이 유한해서(8개) 콜백을 16개까지만 들고 있으면 되었지만, 알림에는 그런 상한이 없습니다. 그래서 알림이 들고 다니는 것은 살아 있는 콜백이 아니라 앱이 언제든 해석할 수 있는 이름입니다.
- Host API는 앱 단위의 훅 하나입니다. `use_notification_activated(move |activation| ...)`가 `key`와 `action`을 받고, 앱은 `session/{id}`를 보고 그 세션을 엽니다. 훅을 부른 컴포넌트가 없으면 사건은 버려집니다.
- **본문을 누르면 Renderer가 앱의 창을 앞으로 가져옵니다.** 창을 앞으로 가져오는 것은 플랫폼의 일이고, 그다음 무엇을 보일지는 Host의 일입니다. 동작 버튼을 누르면 창을 가져오지 않습니다. 동작 버튼이 있는 이유가 창을 열지 않고 처리하는 것이기 때문입니다.
- **알림을 눌러 앱이 새로 시작되는 경우**(iOS와 Android에서 프로세스가 없을 때): Renderer는 그 사건을 들고 있다가 `compose_rust_host_init`이 끝난 뒤 첫 이벤트로 보냅니다. Host가 존재하기 전에 Host로 갈 수는 없으므로, 새 진입점이 아니라 순서로 해결합니다.
- **데스크톱에서 프로세스가 끝나면 Renderer는 자기가 띄운 알림을 거둡니다.** macOS 알림 센터에 남은 알림을 누르면 앱이 다시 시작되는데, 그 알림이 가리키는 세션은 끝난 프로세스의 것이고 새 프로세스는 그것을 모릅니다. 사용자가 앱을 닫은 뒤에 남는 알림은 대부분 누를 수 없는 약속입니다.

#### 36.4 권한

- **권한은 처음 보낼 때 묻습니다.** 앱을 처음 실행하자마자 묻는 것은 사용자가 아직 무엇에 대한 알림인지 모를 때 묻는 것이고, 거절당하기 가장 쉬운 시점입니다. Apple의 지침도 맥락 안에서 물으라고 합니다. 권한 상태가 "아직 묻지 않음"일 때 첫 `PostNotification`이 오면 Renderer가 플랫폼의 권한 요청을 띄우고, 허락되면 그 알림을 띄웁니다.
- **앱이 먼저 물을 수도 있습니다.** 명령 `RequestNotificationPermission`(본문 없음)입니다. 설정 화면에 "세션이 끝나면 알림 받기" 스위치를 두고, 사용자가 켤 때 묻는 경우입니다. 브라우저는 사용자 조작 안에서만 권한을 물을 수 있게 하는데, 이 명령은 그 조작을 처리한 `dispatch_event`가 돌려준 배치에 실려 같은 호출 스택 안에서 적용되므로(PR-1) 그 조건을 그대로 만족합니다. 비동기 경계였다면 이 성질이 없었습니다.
- **권한 상태는 Host가 읽을 수 있습니다.** 이벤트 `NotificationPermissionChanged`(이벤트 태그 25), 페이로드 `state: u32`이고 값은 `NotDetermined=1`, `Granted=2`, `Denied=3`, `Unsupported=4`인 닫힌 열거형입니다. 모르는 값은 `ProtocolError`입니다. Renderer는 시작 후 한 번, 그리고 값이 바뀔 때만 보냅니다(사용자가 OS 설정에서 바꾼 것을 창이 다시 활성이 될 때 확인합니다). `WindowSizeChanged`(20.4)와 같은 규칙이고, 양쪽의 시작값은 `NotDetermined`입니다. Host API는 `use_notification_permission()`입니다.
- 거절된 상태에서 온 `PostNotification`은 Renderer가 버립니다. 오류가 아니므로 `ProtocolError`가 아닙니다. 다시 묻지도 않습니다. 거절한 사용자를 다시 조르는 앱은 그 플랫폼이 금지하거나(iOS는 두 번째 요청을 아예 띄우지 않습니다) 사용자가 싫어하는 앱입니다.
- **Renderer가 알림 대신 일시 메시지를 띄우지 않습니다.** 알림이 필요한 순간은 사용자가 창을 보지 않는 순간이고, 그때 창 안에 뜬 메시지는 아무도 보지 않습니다. 대신 무엇을 보여 줄지는 권한 상태를 읽은 앱이 정합니다.

#### 36.5 플랫폼별 조건과 지원되지 않는 경우

| 플랫폼 | 경로 | 띄우기 위한 조건 |
|---|---|---|
| macOS | `UNUserNotificationCenter` | 앱 번들과 번들 식별자. 서명된 배포 번들(FR-22.6)에서 동작합니다 |
| Windows | 앱 알림(토스트) | AppUserModelID와 그것을 단 시작 메뉴 바로 가기. Renderer가 시작할 때 프로세스의 AppUserModelID를 정하고, 배포 번들이 바로 가기를 만듭니다 |
| Linux | `org.freedesktop.Notifications`(D-Bus) | 그 이름을 가진 알림 데몬이 세션 버스에 있을 것. 동작 버튼은 데몬이 `actions` 기능을 알릴 때만 |
| iOS | `UNUserNotificationCenter` | 권한 |
| Android | `NotificationManager` | Android 13 이상은 `POST_NOTIFICATIONS` 런타임 권한, 8 이상은 채널. 매니페스트의 권한 선언은 앱 빌드가 넣습니다(PR-5.1) |
| Web | Notifications API | 보안 컨텍스트(HTTPS)와 권한. 페이지가 열려 있는 동안만 |

- **조건을 채우지 못하는 환경에서는 권한 상태가 `Unsupported`입니다.** 번들이 없는 JVM 개발 셸의 macOS, AppUserModelID가 없는 Windows 실행, 알림 데몬이 없는 Linux 세션이 여기 해당합니다. 그때 `PostNotification`과 `WithdrawNotification`은 아무 일도 하지 않고, 프로세스가 죽지 않으며, `ProtocolError`도 아닙니다. 플랫폼에 그 기능이 없는 것은 프로토콜 오류가 아니기 때문입니다. FR-27이 모바일의 파일 드롭에 대해, FR-19.3이 창이 이미 있는 플랫폼의 창 설정에 대해 정한 것과 같은 규칙입니다. Host 코드는 플랫폼마다 갈라지지 않습니다.
- 개발 셸에서 `Unsupported`가 되는 것은 숨기지 않습니다. 디버그 빌드는 첫 `PostNotification`에서 그 이유("이 실행에는 번들 식별자가 없어 알림 센터가 알림을 받지 않습니다")를 한 번 로그로 남깁니다.
- **창이 그려지지 않는 동안에도 알림은 나가야 합니다.** 창이 최소화되어 있거나 가려져 있거나 앱이 백그라운드에 있으면 Compose의 프레임 클록이 멈출 수 있고, 그대로 두면 알림이 가장 필요한 순간(사용자가 창을 보지 않을 때)에 배치가 나가지 않습니다. 그래서 PR-3(2026-10-03 개정)에 따라 Renderer는 프레임 클록이 멈춘 동안 온 `request_frame`에 대해 UI 스레드에서 `render_frame`을 직접 한 번 부릅니다. 경계 함수는 그대로이고 바뀌는 것은 Renderer의 예약 방법뿐입니다. Android에서 멈춘(`onStop`) 동안 Host가 프레임 요청을 미뤄 두는 규칙(PR-5)도 알림 대기열이 비어 있지 않을 때는 미루지 않습니다.
- **이 항목은 실행 중인 프로세스가 띄우는 지역 알림입니다.** iOS가 백그라운드 앱을 일시 정지시키거나 Android가 프로세스를 정리하면 Host가 돌지 않으므로 알림을 낼 쪽이 없습니다. 그 경우를 덮는 것은 서버가 보내는 원격 푸시(APNs, FCM)이고, 서버와 기기 토큰이 필요한 다른 기능입니다(36.8).

#### 36.6 와이어

경계 진입점은 하나도 늘지 않습니다. 보내는 것은 기존 배치의 레코드이고, 돌아오는 것은 기존 `dispatch_event`의 이벤트입니다. PR-2의 변경이 아니라 FR-7의 스키마 변경이고, 스키마 해시가 움직입니다. 명령과 이벤트, 세 열거형은 Rust 스키마(`schema.rs`)에 정의하고 Kotlin 쪽 코덱은 codegen이 생성합니다.

명령(Mutation) 레코드, `SetWindow=13` 뒤에 덧붙입니다:

| 태그 | 명령 | 레코드 |
|---|---|---|
| 14 | `PostNotification` | 56바이트: 머리 4, `key`, `title`, `body`, `channel`, `action_1`, `action_2`(각각 `(offset: u32, len: u32)`, 48), `importance: u16`, `presentation: u16` |
| 15 | `WithdrawNotification` | 12바이트: 머리 4, `key`(8) |
| 16 | `RequestNotificationPermission` | 4바이트: 머리만 |

이벤트 레코드, `FilesDropped=23` 뒤에 덧붙입니다:

| 태그 | 이벤트 | 페이로드 |
|---|---|---|
| 24 | `NotificationActivated` | 공통 머리 16바이트(`node_id = 0`, `handler_id = 0`) 뒤에 `action: u32`, `key: (offset, len)` |
| 25 | `NotificationPermissionChanged` | 공통 머리 뒤에 `state: u32` |

- 문자열은 전부 PR-4 규약입니다. 새 전달 수단이 없습니다.
- `importance`, `presentation`, `state`는 닫힌 열거형이고 스키마 해시에 들어갑니다. 모르는 값은 `ProtocolError`입니다.
- 두 이벤트의 페이로드(`u32` 하나와 문자열 하나, 그리고 `u32` 하나)는 지금 `EventPayloadType`에 없는 모양이라 둘을 더합니다.
- Renderer 쪽은 플랫폼별 알림 어댑터 하나씩입니다. 공유 인터프리터는 명령을 해석해 어댑터에 넘기고, 어댑터가 없는 플랫폼은 `Unsupported`를 답하는 기본 구현을 씁니다. 손으로 쓴 경계 접착 코드는 없습니다. 어댑터가 부르는 것은 Renderer가 이미 소유한 플랫폼 API이고(macOS와 iOS는 Kotlin/Native의 플랫폼 라이브러리, Windows와 Linux는 데스크톱 렌더러가 이미 쓰는 경로), Host와 Renderer 사이의 경계가 아닙니다.

#### 36.7 수용 기준

1. macOS, Windows, Linux(GNOME) 배포 빌드에서 `PostNotification`이 그 플랫폼의 알림으로 나타나고, 제목과 본문이 보낸 글자와 같습니다. 수동 확인이며 native-image 빌드에서 기록합니다. [**손 확인 대기**: darkpyonix#141(macOS, Linux, Windows)]
2. 본문을 누르면 `NotificationActivated`가 보낸 `key`와 `action = 0`을 싣고 **정확히 한 번** 오고, 앱의 창이 앞으로 옵니다. 동작 버튼을 누르면 그 번호가 오고 창은 앞으로 오지 않습니다. [**논리 증명, 손 확인 대기**: `fr36_a_press_reaches_the_host_exactly_once_with_its_key_and_action`, `fr36_an_activation_knows_whether_a_button_was_pressed`, `fr36_linux_a_press_comes_back_as_its_key_and_only_the_body_raises_the_window`. 실제 알림 센터에서는 darkpyonix#141]
3. 같은 `key`로 두 번 보내면 알림 센터에 하나만 남고 두 번째 내용이 보입니다. `WithdrawNotification`을 보내면 사라집니다. [**논리 증명, 손 확인 대기**: `fr36_the_same_key_replaces_and_a_withdrawal_takes_it_away`, `fr36_linux_the_same_key_replaces_the_notification_it_posted`, `fr36_linux_withdrawing_closes_the_notification`. darkpyonix#141]
4. 권한이 `NotDetermined`일 때 첫 `PostNotification`이 플랫폼의 권한 요청을 띄우고, 허락하면 그 알림이 나타나며 `NotificationPermissionChanged(Granted)`가 한 번 옵니다. 거절하면 알림이 나타나지 않고 `Denied`가 한 번 오며, 그 뒤의 `PostNotification`은 권한을 다시 묻지 않습니다. [**논리 증명, 손 확인 대기**: `fr36_the_first_post_asks_for_permission_and_a_yes_shows_it`, `fr36_a_no_drops_the_notification_reports_denied_once_and_is_never_asked_again`, `fr36_permission_is_reported_once_and_then_only_when_it_changes`, `fr36_the_application_can_ask_first_and_only_one_prompt_is_up_at_a_time`. darkpyonix#141]
5. 창이 활성인 동안 `WhenInactive` 알림은 나타나지 않고 `Always` 알림은 나타납니다. [**논리 증명, 손 확인 대기**: `fr36_when_inactive_is_dropped_while_the_window_is_active_and_always_is_shown`. darkpyonix#141]
6. 워커 스레드에서 `NotificationSender`로 보낸 알림이, 창이 최소화된 상태에서 1초 안에 나타납니다. 그동안 사용자 코드가 경계 함수를 부르지 않습니다. [**논리 증명, 손 확인 대기**: 워커에서 보낸 알림이 프레임을 한 번 요청하고 다음 배치에 실리는 것은 `fr36_a_worker_notification_sender_queues_requests_a_frame_and_rides_the_next_batch`. 최소화된 창에서 1초 안에 나타나는지는 darkpyonix#141. [leader 승인] (darkpyonix leader, 2026-12-28, #29)]
7. 번들 식별자가 없는 실행(JVM 개발 셸)에서 권한 상태가 `Unsupported`이고, `PostNotification`이 프로세스를 죽이지 않으며 `ProtocolError`를 내지 않습니다. [**증명됨**: `fr36_a_run_that_cannot_show_notifications_says_so_and_carries_on`, `fr36_linux_a_session_with_a_daemon_is_granted_and_one_without_is_unsupported`]
8. iOS와 Android에서 프로세스가 없을 때 알림을 눌러 앱이 시작되면, `NotificationActivated`가 `compose_rust_host_init` 다음의 첫 이벤트로 옵니다. 수동 확인입니다. [**논리 증명, 손 확인 대기**: `fr36_a_press_that_started_the_application_is_the_first_event_after_init`, `fr36_the_generated_activity_hands_notification_presses_to_the_renderer`. iOS와 Android 기기에서는 darkpyonix#141]
9. 데스크톱 앱을 끝내면 그 앱이 띄운 알림이 알림 센터에서 사라집니다. [**논리 증명, 손 확인 대기**: `fr36_ending_the_process_takes_back_what_a_desktop_showed`, `fr36_linux_ending_the_process_closes_what_it_showed`. darkpyonix#141]
10. 세 명령과 두 이벤트가 PR-4 프로토콜 벡터에 들어가 양쪽에서 같은 바이트로 왕복합니다. 모르는 `importance`와 `state` 값이 `ProtocolError`가 되고 프로세스가 죽지 않습니다. [**증명됨**: `fr36_notification_commands_round_trip_at_their_fixed_lengths`, `fr36_notification_events_round_trip_fixed_layout`, `fr36_unknown_importance_and_presentation_are_protocol_errors`, `fr36_unknown_permission_state_is_a_protocol_error`, `fr36_a_notification_record_of_the_wrong_length_is_rejected`, `fr36_an_activation_naming_a_third_button_is_a_protocol_error`, `fr36_the_notification_records_in_the_vector_decode_to_the_same_values`, `fr36_the_notification_events_encode_to_the_vector_bytes`]
11. 경계 진입점 목록(PR-2)이 이 변경 전과 같습니다. [**증명됨**: 경계 진입점이 다섯 개뿐이라는 `pr2_boundary_surface_unchanged_by_storage`, `pr2_boundary_surface_unchanged_by_file_dialog`, `pr2_boundary_surface_unchanged_by_web_files`가 FR-36이 들어간 트리에서 통과합니다]
12. Android 13 이상에서 `POST_NOTIFICATIONS` 권한 요청이 나타나고, 서로 다른 `channel` 두 개가 설정 화면에 두 채널로 보입니다. 수동 확인입니다. [**손 확인 대기**: darkpyonix#141(Android 13). 매니페스트의 권한 선언은 `fr36_the_android_manifest_declares_the_notification_permission_once`]

#### 36.8 열린 질문

1. **원격 푸시.** 백그라운드에서 정지된 iOS 앱과 정리된 Android 프로세스는 지역 알림을 낼 수 없습니다. 요청한 앱의 세션이 원격 기계에서 돈다면, 폰에서 "세션이 끝났습니다"를 받으려면 APNs/FCM 원격 푸시가 필요합니다. 그것은 서버, 기기 토큰 등록, 그리고 토큰을 Host에 알리는 이벤트가 필요한 별도 요구사항입니다. 요청한 앱이 폰에서 이것을 필요로 하는지 확인이 필요하고, 필요하다면 별도 SPEC 항목으로 씁니다.
2. **알림에서 바로 승인하기.** 동작 버튼 둘이 있으면 앱은 "승인/거절"을 알림 위에 둘 수 있습니다. 사용자가 요청 내용을 보지 않고 승인하게 되는 길이기도 합니다. 이것은 요청한 앱의 제품 판단이고 프레임워크는 버튼을 막지 않지만, 그쪽 결정이 필요합니다.
3. **데스크톱에서 종료 시 알림 거두기(36.3).** 정했지만 macOS 관례(종료 뒤에도 알림이 남고 누르면 앱이 뜸)와 다릅니다. 반대로 정하면 "앱이 새로 시작되며 받은 `key`를 Host가 해석할 수 있어야 한다"는 요건이 데스크톱에도 생깁니다.
4. **Windows의 바로 가기.** 압축을 푼 실행 파일 하나(INTENT D17)는 시작 메뉴 바로 가기가 없어 토스트를 띄울 수 없습니다. Renderer가 첫 실행에 바로 가기를 만드는 것은 사용자의 시작 메뉴를 앱이 건드리는 일이라 설치 프로그램(FR-22.6의 배포 번들)의 일로 두었습니다. 설치 없이 도는 단일 실행 파일에서는 `Unsupported`가 됩니다. 이 결과를 받아들일지 확인이 필요합니다.

### FR-38 코드 편집기 `CodeEditor` (`Draft`)

여러 줄의 코드를 보여 주고 고치는 위젯입니다. 줄 번호, 구문 색, 그리고 Host가 범위로 붙이는 장식(밑줄, 줄 위 인레이, 호버 앵커, 고스트 텍스트)을 그립니다. 요청한 앱(Ember)은 이 위에 진단 밑줄, CodeLens, Hover, 인라인 완성을 얹습니다. 웹뷰가 없으므로(C1) 브라우저의 편집기를 빌려 올 수 없고, 편집기는 Compose 위에 따로 있어야 합니다.

#### 38.1 텍스트는 Renderer가 소유하고, Host는 확정된 변경만 받습니다

- 편집 중인 버퍼는 Renderer의 것입니다. `TextField`가 비제어인 것(D5, FR-5)과 같은 이유입니다. 글자 하나마다 Host를 왕복하면 입력 지연이 프레임 하나 이상 늘어납니다(NFR-9). 커서, 선택, 스크롤 위치, 실행 취소 기록도 Renderer의 것입니다.
- **IME 조합 중인 글자는 Host로 가지 않습니다(D5).** 조합이 확정된 뒤에만 변경으로 나갑니다.
- 입력은 Compose의 플랫폼 텍스트 입력을 거칩니다(C5). 편집기가 키 이벤트를 직접 받아 글자를 넣는 경로는 두지 않습니다.
- 문서에는 버전이 있습니다. Host가 처음 준 내용이 버전 0이고, 확정된 변경 하나마다 1씩 늘어납니다.
- 처음 내용은 `Text`(속성 1)입니다. Host가 보낸 `Text`가 Renderer의 현재 버퍼와 글자 단위로 같으면 아무것도 하지 않습니다. 다른 컨트롤처럼 앱이 받은 변경을 자기 신호에 다시 써도 커서와 실행 취소 기록이 남습니다. 다르면 문서 전체를 바꾸고 버전 0부터 다시 시작합니다(파일 열기). 같은 내용으로 다시 열려면 노드의 key를 바꿔 새 노드로 엽니다. 새 노드는 새 문서입니다.

#### 38.2 증분 변경 이벤트

- 확정된 변경마다 이벤트 하나: `(version, start_line, start_column, end_line, end_column, text)`. 바뀌기 전 문서 기준의 범위를 새 글자로 바꿨다는 뜻이고, LSP의 `TextDocumentContentChangeEvent`와 같은 모양입니다. 언어 서버나 확장 호스트 쪽 문서 동기화를 이 이벤트만으로 할 수 있어야 합니다.
- 열(column)은 UTF-16 코드 단위입니다. LSP와 VS Code가 쓰는 단위이고, 다른 단위를 쓰면 앱의 연결 계층에서 모든 범위를 다시 세야 합니다. 줄과 열은 0부터 셉니다.
- 붙여넣기, 실행 취소처럼 여러 범위를 한 번에 바꾸는 동작은 같은 프레임 안에 변경 이벤트 여럿으로 나갑니다. 각자 버전이 하나씩 늘어납니다.
- 이벤트는 기존 이벤트 경로(`dispatch_event`)로 가고, 핸들러는 기존 `OnValueChange`(속성 6)입니다. 새 경계 진입점은 없습니다(PR-2).
- `text`는 다른 이벤트의 문자열과 같이 PR-4의 문자열 규약으로 갑니다. 큰 붙여넣기(수 MB)도 같은 경로입니다.

#### 38.3 Host가 문서를 바꾸는 경로

- Host는 편집 명령 `EditCode(request_id, base_version, range, text)`로 바꿉니다(서식 맞춤, 완성 수락, 원격 파일 다시 읽기).
- Renderer는 `base_version`이 현재 버전보다 오래되었으면 그 사이의 변경을 거쳐 범위를 옮긴 뒤 적용합니다. 옮긴 범위가 사용자가 그 사이에 고친 곳과 겹치면 적용하지 않고 거절 이벤트(`CodeEditRejected`, 핸들러 `OnEditRejected`)를 보냅니다. Host가 사용자의 입력을 덮어쓰지 않습니다.
- Host가 적용한 편집도 변경 이벤트로 다시 나갑니다. 그래서 Host와 그 너머(언어 서버, 확장 호스트)가 보는 버전이 하나로 이어집니다.
- **묶음 편집 `EditCodeGroup`: 전부 적용하거나 하나도 적용하지 않습니다**(이슈 #496, Ember의 찾아 바꾸기 "모두 바꾸기"). 편집 여러 개를 명령 하나에 담아 보냅니다. 승인: 감독자 B(위임 권한), 요구: Ember 에디터 담당.
  - **좌표는 `base_version` 문서 기준입니다.** 묶음 안의 모든 편집이 같은 문서(`base_version`의 문서)에 대한 범위이고, 앞의 편집이 뒤의 편집 좌표를 흔들지 않습니다. 순서는 상관없습니다. Renderer가 정렬하고 검증합니다. 편집끼리는 겹치면 안 됩니다. 맞닿는 것(앞 편집의 끝이 뒤 편집의 시작)은 겹침이 아닙니다. 같은 자리에 삽입이 둘이면 목록 순서대로 이어 붙습니다.
  - **`base_version` 검사는 묶음당 한 번입니다.** `base_version`이 현재보다 오래되었으면 모든 범위를 `EditCode`와 같은 규칙으로 한꺼번에 옮깁니다. 하나라도 사용자가 그 사이에 고친 곳과 겹치면 묶음 전체를 거절합니다.
  - **원자적입니다.** 하나라도 적용할 수 없으면 문서는 한 글자도 바뀌지 않습니다. 일부만 적용된 상태는 없습니다.
  - **응답은 묶음당 정확히 하나, `CodeEditGroupResult`입니다.** 묶음의 `request_id`를 그대로 싣고, 적용(`Applied`), 거절(`Rejected`, 사용자가 그 사이에 고친 곳과 겹침), 너무 오래됨(`TooOld`, `base_version`이 Renderer가 기억하는 변경보다 오래되어 범위를 옮길 수 없음), 무효(`Invalid`, 묶음 자체가 말이 안 됨) 가운데 하나와, 처음 문제가 된 편집의 순번을 알려 줍니다. 앱의 대응이 다르므로(`Rejected`는 문서를 다시 읽고 다시 보내고, `TooOld`는 문서 전체를 다시 맞추는 것) 이유를 따로 필드로 두지 않고 상태 값으로 가립니다. 의미가 틀린 묶음(`Invalid`)에도 `ProtocolError`는 보내지 않습니다. `ProtocolError`(NFR-7)는 아래 표의 마지막 행처럼 와이어 자체가 깨진 경우에만 갑니다. 기존 `CodeEditRejected`는 `EditCode` 전용으로 그대로입니다.
  - **변경 이벤트는 편집마다 하나, 버전은 편집마다 +1입니다.** Renderer는 문서 뒤쪽 편집부터 적용하므로 각 이벤트의 범위는 그 이벤트 직전 문서 기준입니다(기준 2가 그대로 지켜지고, `CodeChanged`를 `version == 직전 + 1`일 때만 받는 쪽도 틈 없이 받습니다). 이벤트들은 같은 프레임에서 `CodeEditGroupResult`보다 앞에 나갑니다.
  - **실행 취소 한 단계입니다.** 묶음 전체가 한 번의 실행 취소로 되돌아가고, 다시 실행으로 모두 돌아옵니다. 사용자의 타이핑과 합쳐지지 않습니다. 묶음은 UI 스레드에서 명령 하나로 적용되므로 사용자 입력이 그 사이에 끼어들 수 없습니다.
  - **기존 `EditCode`는 그대로입니다.** 지금의 동작은 이렇습니다. 같은 `base_version`으로 `EditCode`를 연달아 보내면 각각 그 이후의 모든 변경(앞서 적용된 같은 열의 편집 포함)에 대해 범위가 옮겨져 적용되고, 앞 편집의 변경과 겹치는 편집만 `CodeEditRejected`로 돌아오며 앞의 것은 적용된 채 남습니다. 편집마다 실행 취소 한 단계입니다. 원자적이지 않으므로 "모두 바꾸기"에는 `EditCodeGroup`을 씁니다.
  - **Rust**: `Batch::edit_group(node_id, request_id, base_version, &[(CodeRange, &str)])`가 명령 하나를 씁니다. 에디터 핸들(`CodeEditorHandle`)은 이 저장소 밖(dioxus-compose)에서 이 호출을 감쌉니다. 편집이 없는 묶음은 아무것도 쓰지 않습니다.

  상황별 결과:

  | 상황 | 문서 | 변경 이벤트 | `CodeEditGroupResult.status` | `ProtocolError` |
  |---|---|---|---|---|
  | 겹치지 않는 편집들, `base_version`이 현재 | 모두 적용 | 편집마다 하나, 뒤쪽 편집부터, 버전 +1씩 | `Applied` | 없음 |
  | `base_version`이 오래됨, 사용자가 고친 곳과 안 겹침 | 범위를 옮겨 모두 적용 | 위와 같음 | `Applied` | 없음 |
  | `base_version`이 오래됨, 한 편집이라도 사용자가 고친 곳과 겹침 | 변화 없음 | 없음 | `Rejected`(순번은 처음 겹친 편집) | 없음 |
  | `base_version`이 Renderer가 기억하는 것보다 오래됨 | 변화 없음 | 없음 | `TooOld`(순번 0) | 없음 |
  | 편집끼리 겹침 | 변화 없음 | 없음 | `Invalid`(순번은 뒤쪽 겹친 편집) | 없음 |
  | 범위가 문서 밖이거나 시작이 끝보다 뒤 | 변화 없음 | 없음 | `Invalid`(순번은 그 편집) | 없음 |
  | `base_version`이 현재 버전보다 앞섬 | 변화 없음 | 없음 | `Invalid`(순번 0) | 없음 |
  | 편집이 하나도 없음 | 변화 없음, 실행 취소 단계도 늘지 않음, 버전 그대로 | 없음 | `Applied`(결과의 `base_version`과 `current_version`이 모두 지금 문서의 버전. 보낸 `base_version`은 보지 않습니다) | 없음 |
  | 와이어가 깨짐(레코드 길이나 인코딩 오류). 머리의 `node_id`와 `request_id`를 읽을 수 있으면 | 변화 없음 | 없음 | 그 `request_id`로 `Invalid`(순번 0)를 `ProtocolError` 뒤에 한 번 | 한 번 |
  | 와이어가 깨져서 머리조차 읽을 수 없음 | 변화 없음 | 없음 | 보낼 수 없음 | 한 번 |
- 문서 전체 교체(파일 열기)는 버전 0부터 다시 시작합니다(38.1).

#### 38.4 장식

- 장식은 `(version, range, kind, ...)` 목록이고, Host가 `Decorations` 속성으로 통째로 보냅니다. 종류는 넷입니다.
  - **밑줄**: 심각도(오류, 경고, 정보, 힌트)마다 `ColorRole`. 리터럴 색은 받지 않습니다. 역할을 보내지 않으면 디자인 시스템이 심각도에 맞는 역할을 고릅니다. 밑줄의 모양(물결인지, 굵기)은 디자인 시스템이 정합니다.
  - **줄 위 인레이**: 한 줄 위에 끼우는 짧은 글(CodeLens). 누르면 장식 활성 이벤트(`DecorationActivated`, 핸들러 `OnDecorationClick`)가 앱이 그 장식에 붙인 id를 싣고 갑니다.
  - **호버 앵커**: 그 범위 위에 포인터가 머물면 Host로 호버 이벤트(`CodeHovered`, 앱이 그 장식에 붙인 id)가 갑니다. 앵커가 없는 자리에 머물면 장식 없이 위치만 싣고 갑니다. 포인터가 떠나면 같은 이벤트가 떠남으로 한 번 갑니다. 머무는 시간은 디자인 시스템이 정하고(`Tooltip`의 지연과 같은 부류), 머무는 동안 다시 보내지 않습니다. 팝업 내용은 Host가 기존 `Tooltip`/오버레이 위젯으로 그립니다.
    - **눌린 수정키(이슈 #1089).** `CodeHovered`는 `modifiers: u32`를 싣습니다. 비트는 `KeyDown`의 수정키와 같습니다(shift, ctrl, alt, meta). 포인터가 머무는 동안 눌린 수정키가 바뀌면 새 비트로 `Rest`를 다시 보냅니다. 그래서 움직임 없이 Alt를 떼는 것도 전달됩니다. Rust에서는 `CodeHover::modifiers: Modifiers`이고, `KeyEvent`가 쓰는 `Modifiers` 타입을 그대로 씁니다. 테스트: `fr38_hover_reports_held_modifiers`, `fr38_hover_resends_rest_when_modifiers_change`.
    - **포인터 위치(이슈 #1091).** `CodeHovered`는 `x_dp: f32`, `y_dp: f32`를 싣습니다. 창 좌표(dp)로 잰 포인터의 위치이고, `Rest`와 `Leave` 모두 싣습니다. Rust에서는 `CodeHover::pointer: (f32, f32)`입니다. 테스트: `fr38_hover_carries_window_position`.
    - 두 필드로 레코드는 36바이트에서 52바이트가 됩니다. 머리 16, 장식 8, 줄, 열, 단계, 수정키 각 4, x, y 각 4, 예약 4입니다.
  - **고스트 텍스트**: 커서 위치에 흐리게 보이는 제안(인라인 완성). Tab으로 수락하면 Renderer가 일반 편집으로 넣어 변경 이벤트를 먼저 보내고, 이어서 같은 프레임 안에 그 장식의 id를 실은 `DecorationActivated`를 보냅니다. 순서는 늘 이렇습니다. Esc나 다른 입력이면 사라집니다.
- **장식은 편집을 따라갑니다.** Host가 버전 n 기준으로 보낸 장식은, 그 뒤 사용자가 고칠 때마다 Renderer가 범위를 옮깁니다. 지워진 범위의 장식은 사라집니다. 새 목록이 올 때까지 Host는 아무것도 하지 않아도 됩니다.
- 구문 색은 장식이 아니라 색 역할이 붙은 스팬입니다(`SyntaxSpans`). 역할은 코드 색 역할(FR-13.1-3)의 23개이고, 강조기는 FR-13.1-3처럼 Host 쪽에 있습니다. 장식과 같이 편집을 따라갑니다.

#### 38.5 기본기

- 줄 번호, 현재 줄 표시, 탭 폭(`TabWidth` 속성), 자동 들여쓰기는 직전 줄의 들여쓰기 유지까지.
- 저장: 플랫폼 저장 단축키(macOS Command S, 그 밖 Control S)가 Host로 저장 이벤트(`CodeSaveRequested`, 현재 버전, 핸들러 `OnSave`)를 보냅니다. 파일에 쓰는 일은 Host의 몫입니다(PR-3).
- 선택과 복사, 잘라내기, 붙여넣기, 실행 취소와 다시 실행은 Renderer가 합니다.
- **큰 파일**: 십만 줄 파일이 열리고, 스크롤과 입력이 프레임 예산(NFR-9) 안에 있어야 합니다. 보이지 않는 줄은 그리지 않습니다.
- 여러 커서와 찾기는 이 항목에 넣지 않고 따로 엽니다(요청한 앱이 후순위로 정했습니다).
- **역할만 내보냅니다**(FR-14.1). 줄 번호 영역, 현재 줄 표시, 밑줄 굵기, 고스트 텍스트의 흐림은 디자인 시스템의 답입니다. 글자는 `Mono` 타입 역할입니다. Renderer 쪽 확장은 `ComponentRules`에 `codeEditor()` 하나를 더하고, 21.6처럼 기본 구현을 둡니다.
- **글이 닿지 않는 곳을 누름** `[leader 승인]` (darkpyonix leader, 2026-12-26, 이슈 #1293): 글이 닿지 않는 곳(마지막 줄 아래, 첫 줄 위, 글 옆)을 누르면 편집기가 포커스를 받고 커서가 가장 가까운 자리로 갑니다. 마지막 줄 아래면 문서의 끝입니다. 거기서 끌면 선택됩니다. 손가락은 떼는 때에 정해집니다(`fr38_a_press_under_the_last_line_focuses_the_editor_at_the_end`).

#### 38.6 와이어

경계 진입점은 늘지 않습니다. 위젯, 속성, 명령, 이벤트, 장식과 스팬 레코드는 Rust 스키마에 정의하고 Kotlin 쪽 코덱은 codegen이 생성합니다(FR-7). 스키마 해시가 움직입니다.

- 위젯 태그 43 `CodeEditor`.
- 속성 태그는 15.2.2의 규칙대로 블록 100-109를 엽니다.

| 태그 | 속성 | 값 |
|---|---|---|
| 100 | `Decorations` | 장식 레코드의 블롭(아래) |
| 101 | `SyntaxSpans` | 구문 스팬 레코드의 블롭(아래) |
| 102 | `TabWidth` | i64, 칸 수. 보내지 않으면 디자인 시스템의 값 |
| 103 | `OnEditRejected` | 핸들러 id |
| 104 | `OnHover` | 핸들러 id |
| 105 | `OnSave` | 핸들러 id |
| 106 | `OnDecorationClick` | 핸들러 id |

  나머지는 기존 태그입니다. 처음 내용은 `Text`(1), 변경 이벤트의 핸들러는 `OnValueChange`(6)입니다.
- 장식 레코드, 44바이트: `version: u32`, `kind: u16`(`Underline=1`, `CodeLens=2`, `HoverAnchor=3`, `GhostText=4`), `severity: u16`(`Error=1`, `Warning=2`, `Information=3`, `Hint=4`, 밑줄이 아니면 0), `color: u16`(`ColorRole`, 0이면 디자인 시스템이 고름), 예약 `u16`, `start_line`, `start_column`, `end_line`, `end_column`(각 `u32`), `id: u64`(앱이 고른 장식 id. 0이면 누를 수 없고 활성, 호버 이벤트에 실리지 않음), `text: (offset: u32, len: u32)`(CodeLens와 고스트 텍스트의 글자, 블롭 끝에 놓임. `Canvas`의 글자 명령과 같은 방식).
- 구문 스팬 레코드, 32바이트: `version: u32`, `start_line`, `start_column`, `end_line`, `end_column`(각 `u32`), `paint: Paint`(u64), `style: u32`(하위 16비트는 글꼴 굵기 0=상속 또는 1-1000, 비트 16은 기울임, 비트 17은 밑줄. 0이면 편집기 기본 글꼴 스타일을 그대로 씁니다. 이슈 #863).
- 명령(Mutation), FR-36의 16 뒤에 덧붙입니다:

| 태그 | 명령 | 레코드 |
|---|---|---|
| 17 | `EditCode` | 40바이트: 머리 4, `node_id: u32`, `request_id: u32`(앱이 고르며 거절 이벤트가 그대로 돌려줌), `base_version: u32`, `start_line`, `start_column`, `end_line`, `end_column`(각 `u32`), `text: (offset, len)` |
| 28 | `EditCodeGroup` | 가변 길이: 머리 4, `node_id: u32`, `request_id: u32`, `base_version: u32`, `edits: (offset, len)`. 블롭은 `count: u32` 뒤에 편집 레코드 `count`개(24바이트: `start_line`, `start_column`, `end_line`, `end_column`(각 `u32`), `text: (offset, len)`)와 글자 영역이 놓이고, 레코드의 `offset`은 글자 영역의 시작 기준입니다(장식 블롭과 같은 방식). 번호 26, 27은 다른 항목이 예약했습니다. |

- 이벤트, FR-36의 25 뒤에 덧붙입니다. 공통 머리 16바이트(`node_id`, `handler_id`) 뒤에 페이로드가 오고, 바이트 수는 머리를 포함한 레코드 길이입니다.

| 태그 | 이벤트 | 페이로드 |
|---|---|---|
| 26 | `CodeChanged` | 44바이트: `version: u32`(이 변경 뒤의 버전), `start_line`, `start_column`, `end_line`, `end_column`(바뀌기 전 문서 기준), `text: (offset, len)` |
| 27 | `CodeEditRejected` | 44바이트: `request_id: u32`(거절된 `EditCode`가 실어 보낸 값), `base_version: u32`, `current_version: u32`, 보낸 그대로의 `start_line`, `start_column`, `end_line`, `end_column` |
| 28 | `CodeHovered` | 52바이트: `decoration: u64`(앱이 장식에 붙인 id, 앵커가 없으면 0), `line: u32`, `column: u32`, `phase: u32`(`Rest=1`, `Leave=2`), `modifiers: u32`(`KeyDown`과 같은 비트), `x_dp: f32`, `y_dp: f32`(창 좌표의 포인터 위치), 예약 `u32` |
| 29 | `CodeSaveRequested` | 24바이트: `version: u32`, 예약 `u32` |
| 30 | `DecorationActivated` | 24바이트: `decoration: u64`(앱이 장식에 붙인 id) |

- CodeLens 클릭과 고스트 텍스트 수락은 `DecorationActivated`(이벤트 태그 30)입니다. 장식 블롭 안의 id에는 Host 쪽 리스너가 붙어 있지 않으므로, 편집기 노드의 리스너 하나(`OnDecorationClick`)로 받고 페이로드의 id로 어느 장식인지 가립니다.
- 장식의 id는 앱이 고르는 `u64`이며 0은 "장식 없음"이라 쓰지 않습니다.
- 다섯 이벤트의 페이로드는 지금 `EventPayloadType`에 없는 모양이라 다섯을 더합니다. `kind`, `severity`, `phase`는 닫힌 열거형이고 모르는 값은 `ProtocolError`입니다. 범위가 문서 밖이거나 시작이 끝보다 뒤인 장식, 스팬, 편집은 그 항목만 버리고 `ProtocolError`를 보내며, 프로세스는 죽지 않습니다.
- **묶음 편집의 이벤트와 속성(이슈 #496).** 이벤트 `CodeEditGroupResult`는 태그 51(48, 49는 `FocusGained`, `KeyUp`, 50은 `FileDialogResult`가 쓰므로 51입니다)이고 페이로드는 36바이트입니다: 머리 16바이트 뒤에 `request_id: u32`, `status: u32`(`Applied=1`, `Rejected=2`, `Invalid=3`, `TooOld=4`, 모르는 값은 `ProtocolError`), `base_version: u32`, `current_version: u32`(적용되면 마지막 변경 뒤의 버전, 아니면 지금 문서의 버전), `index: u32`(처음 문제가 된 편집의 순번이고 `Applied`이면 적용한 편집의 수). 핸들러 속성 `OnEditGroupResult`는 속성 태그 194입니다(128은 `Scrim`이 이미 써서 옮겼습니다, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 세 번호는 번호표 소유자의 확인을 받았습니다. 스키마 서술 문자열 끝에 추가하므로(`commands=...,edit_code_group`, `events=...,CodeEditGroupResult`, `properties=...,on_edit_group_result`) **스키마 해시가 바뀝니다**. 다른 항목이 먼저 병합되면 번호는 그대로 두고 서술 문자열의 순서만 태그 순서에 맞춥니다.

#### 38.7 수용 기준

1. 한글 조합 중에는 변경 이벤트가 나가지 않고, 확정되면 한 번 나갑니다(native-image 수동 확인, §6 방식으로 기록).
2. 임의의 편집 열(입력, 붙여넣기, 실행 취소, 여러 줄 삭제)을 거친 뒤, 버전 0의 내용에 변경 이벤트를 차례로 적용한 결과가 Renderer의 버퍼와 같습니다. UTF-16 서로게이트 쌍(이모지)이 들어간 줄을 포함합니다.
3. 오래된 `base_version`의 Host 편집은 범위가 옮겨져 맞는 자리에 들어가고, 사용자가 그 사이에 고친 곳과 겹치면 거절 이벤트가 나갑니다.
4. 버전 n의 밑줄은, 그 앞에 줄을 끼워 넣으면 아래로 따라가고, 그 범위를 지우면 사라집니다. Host로 가는 이벤트 없이 그렇게 됩니다.
5. CodeLens 클릭, 호버, 고스트 텍스트 수락이 각각 이벤트 하나로 Host에 갑니다. 수락은 변경 이벤트를 하나 더 만듭니다.
6. 저장 단축키가 현재 버전을 담은 저장 이벤트를 보냅니다.
7. 십만 줄 파일에서 스크롤과 입력의 프레임 시간이 NFR-9 예산 안이고, 수치를 이 항목에 기록합니다.
8. 일곱 디자인 시스템에서 그려지고 `DesignShowcase`에 나옵니다.
9. 선택이나 커서가 움직이면 `SelectionChanged`가 Host로 갑니다. 한 프레임 안의 여러 움직임은 마지막 하나로 합칩니다. 좌표는 UTF-16 코드 단위이고 서로게이트 쌍 한가운데를 가리키지 않습니다(fr38_selection_change_reaches_the_host).
10. `SetSelection`이 선택을 정하고 `RevealRange`가 그 범위를 보이게 스크롤합니다. 문서 밖이거나 시작이 끝보다 뒤인 범위는 그 명령만 버리고 `ProtocolError`를 보냅니다. `base_version`이 오래되었으면 `EditCode`처럼 범위를 옮긴 뒤 적용합니다(fr38_set_selection_and_reveal_range_apply).
11. 스크롤이나 크기 변화로 보이는 줄 범위가 바뀌면 `VisibleRangeChanged`가 가고, 같은 범위가 연달아 가지 않습니다. 십만 줄 파일의 스크롤 중에도 프레임마다 한 번을 넘지 않습니다(fr38_visible_range_is_reported_once_per_change).
12. 편집기가 포커스를 얻고 잃을 때 `EditorFocusChanged`가 한 번씩 갑니다(fr38_editor_focus_changes_reach_the_host).
13. `Folds`로 접을 수 있는 구간을 보내면 그 줄들이 접히고 접힌 줄은 그려지지 않습니다. 사용자가 접거나 펴면 `FoldChanged`가 가고, `SetFolded`로 Host도 접고 폅니다. 접힌 구간 안의 편집, 선택, 장식은 접힌 줄에 가려져도 문서 좌표를 잃지 않습니다(fr38_folded_ranges_hide_lines_and_report_toggles).
14. `GutterDecorations`가 줄 번호 옆에 그려지고 편집을 따라 움직입니다(기준 4와 같은 규칙). 누르면 `DecorationActivated`가 그 id를 싣고 갑니다(fr38_gutter_decorations_follow_edits_and_activate).
15. IME 조합이 시작되고 끝날 때 `CompositionChanged`가 한 번씩 갑니다. 조합 중인 글자는 이벤트에 실리지 않고 Renderer에만 있습니다(D5). 조합 중에는 `CodeChanged`가 나가지 않는다는 기준 1은 그대로입니다(fr38_composition_signal_carries_no_text, native-image 수동 확인은 기준 1과 함께 §6 방식으로 기록).
16. 변경 표시 막대. 색이 `DiffAdded`, `DiffModified`, `DiffRemoved` 중 하나인 `Bar` 거터 장식은 변경 표시 막대로 그려집니다. 새 장식 종류와 와이어 변경은 없고, 줄마다 레코드 하나입니다. 소유자가 디자인을 목업에 맞추라고 정했고, 값은 목업 `editor.css`의 `.ed-gm`(폭 4px, 오른쪽 간격 `--sp3` 12px, 줄 번호 열 바로 오른쪽)이며 색은 추가가 `DiffAdded`, 수정이 `DiffModified`, 삭제가 `DiffRemoved`입니다(목업에는 삭제 색이 없어 `DiffRemoved`를 씁니다). 승인: 감독자 B(위임 권한), 요청: 감독자 A.
    1. 폭은 4dp 고정이고 줄 높이에 비례하지 않습니다. 막대는 줄 번호 열 바로 오른쪽에 붙고, 그 오른쪽에 12dp 간격을 둔 뒤 코드가 시작됩니다. 막대의 높이는 그 줄의 높이 전부이고, 이어지는 줄의 막대는 끊기지 않고 이어져 보입니다. 위치와 폭은 `CodeEditorLook`의 토큰이고, 디자인 시스템이 값을 바꿀 수 있습니다.
    2. 색이 `Diff*`가 아닌 `Dot`, `Bar`, `Glyph`는 지금과 같은 모양과 자리에 그려집니다. 변경 표시 막대가 있어도 그 장식들은 사라지지 않습니다.
    3. 한 줄에 변경 표시 막대가 둘 이상이면 하나만 그리고 우선순위는 `DiffRemoved`, `DiffModified`, `DiffAdded` 순입니다. 그리지 않은 장식도 문서에서는 지워지지 않고 편집을 따라 움직입니다.
    4. 편집을 따라 움직이는 규칙은 기준 14와 같습니다. 앞에 줄을 끼우면 막대가 아래로 따라가고, 그 줄을 지우면 사라집니다. Host로 가는 이벤트는 없습니다.
    5. 접근성. 변경 표시 막대가 있는 줄의 접근성 설명에 "추가됨", "수정됨", "삭제됨" 중 하나가 붙고(플랫폼 로케일의 낱말), 색만으로 구분하지 않습니다.
    6. 시험 이름은 `fr38_`로 시작합니다. 폭 4dp와 위치는 픽셀 시험으로, 우선순위와 이동은 모델 시험으로, 기존 `Bar` 회귀는 기준 14의 시험이 그대로 통과하는 것으로 확인합니다.
17. 묶음 편집 `EditCodeGroup`(이슈 #496). 승인: 감독자 B(위임 권한).
    1. 겹치지 않는 편집 셋을 `base_version`이 현재인 묶음 하나로 보내면 셋이 모두 적용되고 `CodeEditGroupResult`가 `request_id`와 함께 `Applied`로 정확히 한 번 갑니다(fr38_edit_group_applies_all_edits_and_replies_once).
    2. 변경 이벤트는 편집마다 하나이고, 문서 뒤쪽 편집부터 가며 버전이 하나씩 늘고, 그 이벤트들을 차례로 적용한 결과가 Renderer의 버퍼와 같습니다. 결과 이벤트는 그 뒤에 갑니다(fr38_edit_group_events_are_ordered_and_replayable).
    3. 묶음은 실행 취소 한 번에 모두 되돌아가고 다시 실행 한 번에 모두 돌아옵니다. 직전의 사용자 타이핑과 한 단계로 합쳐지지 않습니다(fr38_edit_group_is_one_undo_step).
    4. 편집끼리 겹치면 문서가 한 글자도 바뀌지 않고 `Invalid`가 한 번 가며 `ProtocolError`는 가지 않습니다(fr38_edit_group_with_overlapping_edits_changes_nothing).
    5. 범위가 문서 밖이거나 시작이 끝보다 뒤인 편집이 하나라도 있으면 나머지도 적용되지 않습니다(fr38_edit_group_with_a_bad_range_changes_nothing).
    6. `base_version`이 오래된 묶음은 사용자가 그 사이에 고친 곳과 겹치지 않으면 범위가 모두 옮겨져 적용되고, 한 편집이라도 겹치면 전체가 `Rejected`입니다(fr38_edit_group_with_a_stale_base_moves_or_rejects_all).
    7. Renderer가 기억하는 것보다 오래된 `base_version`은 전체가 `TooOld`입니다. 사용자와 겹쳐 거절되는 `Rejected`와 상태 값이 다릅니다(fr38_edit_group_older_than_the_history_is_too_old).
    8. 기존 `EditCode`의 동작(개별 거절, 편집마다 실행 취소 한 단계)은 그대로입니다(fr38_edit_code_sequence_keeps_its_behaviour).
    9. 와이어: `EditCodeGroup`(명령 28)과 `CodeEditGroupResult`(이벤트 51)가 묶음 편집 수와 글자(서로게이트 쌍 포함)를 그대로 왕복하고, 프로토콜 벡터에 있습니다(fr38_edit_group_round_trips_on_the_wire).
    10. Rust의 `Batch::edit_group`은 편집이 없으면 아무것도 쓰지 않습니다(fr38_an_empty_edit_group_writes_nothing).
    11. 편집이 하나도 없는 `EditCodeGroup`이 Renderer에 닿으면 문서가 바뀌지 않고, 변경 이벤트가 0개이고, 실행 취소 단계가 늘지 않고, 버전이 그대로이며, `Applied` 결과의 `base_version`과 `current_version`이 같고 지금 문서의 버전입니다(fr38_an_empty_group_changes_nothing_and_replies_applied).
    12. 레코드 길이가 맞지 않는 묶음은 문서를 바꾸지 않고 `ProtocolError` 하나를 보내며, 머리를 읽을 수 있으면 같은 `request_id`로 `Invalid` 결과가 뒤따릅니다. 의미가 틀린 묶음(기준 4, 5)에는 `ProtocolError`가 없습니다(fr38_a_broken_group_record_is_a_protocol_error_and_a_semantic_error_is_not).
18. 글자, 줄 높이, 거터, 색과 픽셀 스크롤(이슈 #544, Ember 디자인 검토 C2). Ember 편집기는 목업 `editor.css`의 13/20, 거터 폭, 테마 색을 써야 하는데, 지금 편집기는 디자인 시스템의 `Mono` 역할(15/20)과 고정 거터로만 그립니다. Code-OSS식 diff는 두 편집기를 픽셀 스크롤로 맞춥니다.
    - 편집기가 `FontSize`, `LineHeight`, `FontFamily`(FR-52 글꼴 스택), `TypeRole` 속성을 받습니다. 받지 않으면 지금처럼 `Mono` 역할입니다. 줄 번호도 같은 크기입니다.
    - 거터 속성: `LineNumbers`(bool, 기본 true), `GutterMinWidthDp`(줄 번호 열 최소 폭), `GutterPaddingDp`, `TextInsetDp`. 받지 않으면 디자인 시스템의 `CodeEditorLook` 값입니다.
    - 색: 컨테이너, 거터, 줄 번호, 현재 줄 번호, 현재 줄 색을 `ColorRole`로 바꿀 수 있습니다(`CodeEditorColors` 레코드 하나). 보내지 않은 칸은 디자인 시스템의 색입니다.
    - 편집기가 실제 줄 높이(px)를 이벤트 `CodeMetrics { line_height_px }`로 처음 그릴 때와 바뀔 때 보고합니다. 스크롤할 때 `CodeScrolled { offset_px }`를 프레임당 최대 한 번 보내고, Host는 편집기 핸들의 `SetScrollOffset { offset_px }` 명령으로 스크롤합니다. 명령과 이벤트 태그는 추가 전용이고 스키마 해시가 움직입니다.
    1. `font_size(13).line_height(20)`인 편집기의 한 줄 높이가 20dp이고 줄 번호도 13sp입니다(fr38_editor_type_and_line_height).
    2. `line_numbers(false)`이면 줄 번호 열이 없고 코드가 `TextInsetDp`에서 시작합니다(fr38_editor_without_line_numbers).
    3. 색 레코드로 준 컨테이너와 거터 색이 픽셀에 나오고, 보내지 않은 칸은 디자인 시스템의 색입니다(fr38_editor_colors_override_the_design_system).
    4. 줄 높이 보고가 실제 그린 줄 높이와 같습니다(fr38_editor_reports_line_height).
    5. 두 편집기 중 하나를 스크롤하면 `CodeScrolled`가 오고, 그 값으로 다른 편집기에 `SetScrollOffset`을 주면 같은 픽셀 위치에 섭니다(fr38_editor_scroll_offset_round_trips).
    6. 와이어(). 속성 `LineNumbers` 178(bool, 없으면 true), `GutterMinWidthDp` 179(여백을 포함한 줄 번호 열의 최소 폭), `GutterPaddingDp` 180, `TextInsetDp` 181(각 f32, dp), `CodeEditorColors` 182(색 레코드의 블롭), `OnCodeMetrics` 183, `OnCodeScrolled` 184(핸들러 id). 색 레코드는 12바이트입니다: `container`, `gutter`, `lineNumber`, `currentLineNumber`, `currentLine`(각 `u16` `ColorRole`, 0이면 디자인 시스템의 색), 예약 `u16`. 모르는 역할이나 길이가 맞지 않는 레코드는 `ProtocolError`를 보내고 디자인 시스템의 색으로 그립니다. 이벤트 `CodeMetrics`(54)와 `CodeScrolled`(55)는 24바이트로, 공통 머리 16바이트 뒤에 `f64` 하나(물리 픽셀)가 오며 `ValueChanged`의 페이로드 모양을 씁니다. 듣는 핸들러가 없으면 보내지 않고, 나중에 붙으면 그때의 값을 한 번 보냅니다. 스크롤 위치가 0인 편집기는 `CodeScrolled`를 보내지 않습니다. 명령 `SetScrollOffset`(30)은 16바이트입니다: 머리 4, `node_id: u32`, `offset_px: f64`(물리 픽셀). 0보다 작으면 맨 위, 문서 끝을 넘으면 끝에 맞추고, 숫자가 아닌 값은 그 명령만 버리고 `ProtocolError`를 보냅니다. 편집기가 아직 크기를 받지 못했으면 첫 배치 뒤에 적용합니다. 편집기는 글자 속성 중 `TypeRole`, `FontSize`, `LineHeight`, `Font`만 받습니다. `Font` 목록을 보내면 역할과 관계없이 그 목록으로 그립니다. `LineNumbers`가 false이면 줄 번호 열과 구분선이 없고, 거터 장식, 접기 표시, 변경 표시 막대의 열은 있을 때만 남습니다.
19. 캐럿과 위치 사각형(이슈 #553). 편집기가 캐럿 사각형을 이벤트 `CaretRect`(이벤트 태그 64: `line`, `column`, `x`, `y`, `width`, `height`, 창 dp, 스크롤과 확대 반영)로 캐럿이 움직이거나 스크롤될 때 프레임당 최대 한 번 보냅니다. 핸들러 속성 `OnCaretRect`(속성 태그 195)가 있을 때만 보냅니다. Host는 편집기 핸들의 위치 질의(명령 `QueryPositionRect`, 명령 태그 39: `request`, `line`, `column`)를 보내고 이벤트 `PositionRect`(이벤트 태그 65: `request`, 사각형 또는 "없음")로 답을 받습니다. 보이지 않는 위치는 "없음"입니다. 제안 목록, 매개변수 힌트, 이름 바꾸기 상자, 호버를 캐럿이나 위치에 붙이는 데 씁니다.
    1. 3번째 줄 5번째 열에 캐럿을 두면 캐럿 사각형이 그 글자의 그려진 위치와 1dp 안에서 같고, 스크롤하면 새 위치가 한 번 옵니다(fr38_editor_reports_the_caret_rect).
    2. 위치 질의는 보이는 위치에 사각형을, 보이지 않는 위치에 "없음"을 한 번 답합니다(fr38_editor_answers_position_rects).
20. 키 미리보기(이슈 #554). 편집기에 `on_key_preview`(핸들러 속성 `OnKeyPreview`, 속성 태그 196)가 있습니다. 편집기가 키를 처리하기 전에 `KeyDown`(12.1과 같은 레코드: code, text, 수정자, repeat)이 Host로 가고, 핸들러가 소비하면(FR-12의 동기 반환값) 편집기는 그 키를 처리하지 않습니다. IME 조합 중에는 보내지 않습니다(12.1의 규칙). 제안 목록이 열린 동안 위, 아래, Enter, Tab, Escape와 F12, F2, Ctrl+Space, Ctrl/Cmd+. 같은 명령 키를 Host가 가져가는 데 씁니다.
    1. 미리보기 핸들러가 Down을 소비하면 캐럿이 움직이지 않고, 소비하지 않으면 지금처럼 움직입니다(fr38_editor_key_preview_consumes_keys).
    2. IME 조합 중에는 미리보기가 가지 않습니다(fr38_editor_key_preview_skips_composition).
21. 수정자와 글자 위치를 가진 포인터(이슈 #555). 편집기에 `on_code_pointer`(핸들러 속성 `OnCodePointer`, 속성 태그 197, FR-46과 같은 종류 마스크)가 있고, FR-46의 포인터 레코드에 그 지점의 글자 위치(`line`, `column`, 글자 위가 아니면 "없음")를 덧붙인 이벤트 `CodePointer`(이벤트 태그 66)를 보냅니다. 버튼, 수정자, 클릭 수, 소비 규칙은 FR-46과 같고, 소비한 Down은 캐럿을 옮기지 않습니다. Cmd/Ctrl+클릭으로 정의로 가고 Cmd/Ctrl+호버로 낱말에 밑줄을 긋는 데 씁니다.
    - **거터 위의 포인터** `[leader, 2026-12-04, 이슈 #1169]`: 포인터가 거터(줄 번호 열, 거터 장식, 접기 표시, 변경 표시 막대의 열) 위에 있으면 `CodePointer`는 `position` 없음에 더해 그 지점의 줄(0부터)을 `gutter_line`으로 싣습니다. 줄에 장식이 없어도 같습니다. 거터 밖이거나 문서의 마지막 줄 아래이면 `gutter_line`은 없음입니다. 와이어는 페이로드 끝에 `gutter_line: u32`를 덧붙이고 `u32::MAX`가 없음입니다(추가 전용, 앞의 필드는 그대로). Rust 페이로드는 `gutter_line: Option<u32>`입니다. 앱은 이것으로 거터의 보조 버튼 누름에 포인터 위치에서 메뉴(중단점 편집 등)를 엽니다. 소비 규칙은 FR-46과 같고, 소비한 거터 Down은 줄 선택을 시작하지 않습니다. 수용 기준: 거터의 3번째 줄 위에서 보조 버튼을 누르면 FR-46대로 `ContextMenu` 종류의 `CodePointer`가 `position` 없음, `gutter_line` 2를 싣고, 그 뗌(Up)은 `button` 2와 `gutter_line` 2를 싣습니다. 장식이 없는 줄에서도 같습니다. 거터에서 소비한 주 버튼 Down은 캐럿을 옮기지 않고, 본문 위에서는 `gutter_line`이 없음입니다(렌더러 `fr38_gutter_pointer_carries_the_line`). 와이어 왕복은 Rust `fr38_gutter_pointer_round_trips`입니다.
    1. Cmd+클릭이 그 글자의 줄과 열, 수정자 `meta`를 싣고 한 번 오고, 핸들러가 소비하면 캐럿이 그대로입니다(fr38_editor_pointer_reports_text_position).
22. 줄 배경과 범위 배경 장식(이슈 #542). 장식에 `LineBackground { line_start, line_end, color: ColorRole }`와 `RangeBackground { range, color: ColorRole }`가 더해집니다(장식 종류 값은 추가 전용으로 뒤에 붙입니다). 줄 배경은 편집기 폭 전체(줄 끝 너머 포함)를 칠하고, 범위 배경은 그 안의 바뀐 글자들을 더 진하게 칠합니다. 색은 `DiffAdded`, `DiffRemoved`, `DiffModified` 같은 역할만 받고, 범위 배경은 호버 강조 역할 `HoverHighlight`(13.1-3, 이슈 #1090)도 받습니다. 줄 배경은 스택 프레임 역할 `StackFrameHighlight`, `FocusedStackFrameHighlight`(FR-97)도 받습니다. 다른 장식과 같이 편집을 따라 움직입니다(기준 4의 규칙).
    1. `DiffAdded` 줄 배경이 그 줄의 편집기 폭 전체를 칠하고(줄 끝 너머 픽셀 포함) 앞에 줄을 끼우면 아래로 따라갑니다(fr38_line_background_spans_the_width_and_follows_edits).
    2. 범위 배경이 그 글자들만 칠합니다(fr38_range_background_paints_its_characters).
23. 스니펫 세션(이슈 #556). 명령 `InsertSnippet { version, range, snippet }`(명령 태그 40). 스니펫은 VS Code 문법의 부분집합입니다: `$1`, `${1:자리 글자}`, `${1|선택,지|}`, `$0`, `\$` 이스케이프. 편집기는 범위를 스니펫의 글자로 바꾸고 세션을 엽니다. Tab과 Shift+Tab이 탭 정지 사이를 오가고, 같은 번호의 자리는 함께 고쳐지며(미러), 선택지 자리는 목록을 엽니다. `$0`에 닿거나 Escape를 누르거나 캐럿이 세션 밖으로 나가면 끝납니다. 삽입은 실행 취소 한 단계이고, 바뀐 글자는 보통의 `CodeChanged`로 갑니다.
    1. `fn ${1:name}(${2:args}) {$0}` 삽입 뒤 캐럿이 `name`을 고른 상태이고, Tab이 `args`로, 다시 Tab이 `$0`로 가며 세션이 끝납니다(fr38_snippet_tab_stops).
    2. 같은 번호 두 자리 중 하나를 고치면 다른 하나도 같은 글자가 됩니다(fr38_snippet_mirrors_edit_together).
24. 보기 영역(이슈 #543). 속성 `ViewZones`(속성 태그 199): 레코드 열 `{ after_line, height_lines: f32, text }`. 영역은 그 줄 뒤에 글자가 아닌 행을 끼웁니다(diff의 빈 맞춤 줄). 캐럿, 선택, 복사가 건너뛰고, 편집을 따라 움직이며(앞에 줄을 끼우면 아래로), 보이는 범위 이벤트는 모델 줄로 보고합니다. `text`가 있으면 흐린 글자로 그립니다. `after_line`이 `u32::MAX`(Rust `ViewZone::before_first_line`)이면 영역은 첫 줄 위에 들어갑니다. 이 영역도 문서와 함께 스크롤되고, 캐럿, 선택, 복사가 건너뛰며, 보이는 범위 이벤트는 모델 줄로 보고합니다. 첫 줄 앞에 줄을 끼우면 영역은 끼운 줄 위에 남습니다(diff의 위쪽에서 지운 줄). 문서 줄 수를 넘는 다른 값은 지금처럼 다룹니다.
    1. 3번째 줄 뒤 2줄 높이 영역이 그 높이만큼 4번째 줄을 아래로 밀고, 아래 화살표가 영역을 건너뛰고, 앞에 줄을 끼우면 영역이 따라갑니다(fr38_view_zones_push_lines_and_are_skipped).
    2. 첫 줄 위 2줄 높이 영역이 있으면 0번 줄이 2줄 아래에 그려지고, 보이는 범위의 첫 줄은 여전히 0이며, 위 화살표가 0번 줄에서 영역으로 가지 않습니다(fr38_view_zone_above_the_first_line).
    - 한 배치 안에서 `Text`, `DocumentKey`와 문서의 줄을 가리키는 목록(`ViewZones`, `Decorations`, `GutterDecorations`, `Folds`, `SyntaxSpans`)이 온 차례는 결과를 바꾸지 않습니다. 목록은 배치가 끝난 문서에 대고 읽습니다. 같은 편집기로 가는 명령이 배치 안에 있으면, 그 앞에 온 목록은 명령보다 먼저 읽습니다(fr38_lists_are_kept_whichever_of_text_and_lists_comes_first, fr38_a_command_finds_the_lists_set_before_it). [leader 승인] (darkpyonix leader, 2026-12-26, #1306)
25. 줄 감싸기(이슈 #548). 속성 `WordWrap`(속성 태그 200): `Off`(기본), `Viewport`, `Column(n)`, `Bounded(n)`(둘 중 좁은 쪽). 긴 줄은 보이는 줄 여러 개로 나뉘고, 위아래 화살표와 Home/End는 보이는 줄을 따르며, 적중 판정, 선택, 장식은 보이는 줄 위에 그려지고, 줄 번호는 첫 보이는 줄에만, 보이는 범위 이벤트는 모델 줄로 보고합니다.
    1. 폭 200dp에서 `Viewport`이면 500자 한 줄이 여러 보이는 줄로 그려지고, 아래 화살표가 같은 모델 줄의 다음 보이는 줄로 갑니다(fr38_word_wrap_viewport_breaks_long_lines).
    2. `Column(40)`이면 40열에서 나뉩니다(fr38_word_wrap_column).
26. 여러 캐럿(이슈 #549). 편집기는 선택 여러 개를 가집니다. 이벤트 `SelectionsChanged`(이벤트 태그 67, 선택 목록: anchor와 active 쌍들, 첫째가 주 선택)와 명령 `SetSelections`(명령 태그 41). Alt+클릭이 캐럿을 더하고, Cmd/Ctrl+D가 다음 같은 글자를 더하고, Alt+Cmd/Ctrl+위/아래가 위아래 줄에 더합니다. 타이핑, 지우기, 붙여넣기는 모든 선택에 적용되고 실행 취소 한 단계입니다. Escape가 주 선택 하나로 돌아갑니다. 기존 `SelectionChanged`는 주 선택을 계속 보냅니다.
    1. 세 줄에 캐럿 셋을 두고 "x"를 치면 세 줄 모두에 들어가고 실행 취소 한 번에 모두 사라집니다(fr38_multi_cursor_types_at_every_caret).
    2. Cmd/Ctrl+D가 다음 일치를 더합니다(fr38_multi_cursor_add_next_match).
27. 미니맵(이슈 #550). 속성 `Minimap`(속성 태그 201): `Off`(기본), `Right`, `Left`. 줄인 문서 전체와 보이는 영역 표시를 그리고, 누르거나 끌면 그 자리로 스크롤하며, 장식(진단, 찾기 결과, diff 줄 배경) 표시를 보입니다.
    1. `Right`인 편집기의 오른쪽에 미니맵이 그려지고, 그 아래쪽 4분의 3 지점을 누르면 문서의 그 자리로 스크롤됩니다(fr38_minimap_click_scrolls).
28. 줄 끝 장식(이슈 #528). 장식 종류 `AfterLine { line, text, color: ColorRole }`(장식 종류 값 7, 추가 전용). 그 줄의 마지막 글자 뒤에 흐린 글자를 그립니다(Code-OSS의 git blame 줄 끝 표시). 글자가 아니므로 선택, 복사, 캐럿 이동, 적중 판정에 들어가지 않고, 편집을 따라 줄과 함께 움직입니다(기준 4의 규칙).
    1. 장식 글자가 줄 끝 뒤에 그려지고, End 키가 그 앞에서 멈추며, 줄 전체를 복사해도 장식 글자가 들어가지 않습니다(fr38_after_line_decoration_is_not_text).
29. 스크롤되는 내용 여백, 고정 거터 열, 현재 줄 거터 배경(이슈 #816, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). Ember 편집기 목업(`editor.css`: 첫 줄 위 8px 여백이 문서와 함께 스크롤되고, 파일에 접기나 변경 막대가 없어도 본문 시작 x가 72px로 고정되며, 현재 줄 강조가 거터까지 한 줄로 이어지고 현재 줄 번호가 본문 글자색으로 그려짐)을 맞추기 위해 세 가지를 더합니다. 기본값은 지금과 같습니다.
    - **스크롤되는 내용 여백**: dioxus-compose `CodeEditor`의 `content_padding_dp: (top, bottom)`와 `content_padding_top_dp`(속성 `ContentPaddingDp`, 속성 태그 210, 8바이트 `[top_dp: f32, bottom_dp: f32]`). 첫 줄 위와 마지막 줄 아래에 문서와 함께 스크롤되는 여백(dp)을 둡니다. 스크롤이 0일 때 첫 줄은 `top`만큼 아래에서 시작하고 스크롤하면 위로 밀려 올라가며, 거터 배경과 구분선은 뷰포트 높이를 그대로 채웁니다. 음수나 숫자가 아닌 값은 `ProtocolError`입니다.
    - **고정 거터 열**: dioxus-compose `CodeEditor`의 `fixed_gutter_columns`(속성 `FixedGutterColumns`, 속성 태그 211, bool, 기본 false). 참이면 문서에 현재 접기 구간이나 변경 표시 막대가 없어도 접기 열(`rowPx`)과 변경 표시 막대 열(`changeBarWidth + changeBarGap`, 16dp) 자리를 항상 남겨, 파일마다 본문 시작 x 좌표가 흔들리지 않게 합니다.
    - **현재 줄 거터 색**: `CodeEditorColors` 레코드(12바이트)의 마지막 예약 2바이트(오프셋 10)를 `current_line_gutter: Option<ColorRole>`로 씁니다. 지정하면 캐럿이 있는 줄(선택이 접혀 있을 때)의 거터 배경에 그 역할 색을 칠하고 그 위에 현재 줄 번호(기존 `current_line_number` 역할)와 거터 장식을 그립니다. 지정하지 않으면 지금처럼 거터 기본 배경을 유지합니다.
    1. `content_padding_top_dp(8.0)`인 편집기에서 스크롤 0일 때 첫 줄이 8dp 아래에 놓이고, 8dp만큼 스크롤하면 첫 줄이 뷰포트 맨 위에 닿습니다(fr38_editor_content_padding_scrolls_with_document).
    2. `fixed_gutter_columns`가 참인 편집기에서 접기와 변경 막대가 없는 문서와 있는 문서의 본문 시작 x 좌표가 같습니다(fr38_editor_fixed_gutter_columns_keep_text_start_constant).
    3. `CodeEditorColors::new().current_line(SurfaceVariant).current_line_gutter(SurfaceVariant).current_line_number(OnSurface)`를 주면 캐럿 줄의 거터 픽셀이 `SurfaceVariant`로 칠해지고 줄 번호가 `OnSurface`로 그려집니다(fr38_editor_current_line_gutter_and_number_colors).
30. [leader, provisional] (darkpyonix leader, 2026-11-15) **캐럿 따라가기(#841).** 캐럿이 키나 입력으로 움직이면 편집기는 캐럿 줄 전체가 뷰포트 안에 들어오도록 필요한 만큼만 스크롤한다(위로 넘으면 줄 위가 맨 위에, 아래로 넘으면 줄 아래가 맨 아래에). 뷰포트 안의 이동은 스크롤하지 않고, 내용 여백도 계산에 넣는다 (fr38_caret_move_keeps_the_whole_caret_line_in_view, fr38_caret_move_keeps_the_whole_caret_line_in_view_with_content_padding).
31. **문서를 따라가는 실행 취소 기록 (이슈 #1296, 요청: Ember #1514, [leader 승인] (darkpyonix leader, 2026-12-26, #1296)).** `CodeEditor::document_key(key)`(속성 `DocumentKey`, 속성 태그 280, String, 기본 없음)로 앱이 문서에 이름을 붙인다. 이름이 있는 문서의 실행 취소와 다시 실행 기록, 선택은 편집기 노드가 아니라 문서에 딸린다. 다른 창의 편집기로 옮기거나, 한 편집기에서 다른 문서를 보였다가 돌아와도 남는다. 이름이 없으면 지금과 같다. 이름은 앱 안에서 문서 하나만 가리켜야 한다. 파일 경로만으로는 다른 컴퓨터나 다른 폴더의 같은 경로와 섞이므로, 그런 앱은 컴퓨터와 폴더도 이름에 넣는다. 기록은 계속 Renderer의 것이고(38.1) Host로 가지 않는다.
    - **맡기기.** 편집기의 이름이 바뀌거나 편집기가 없어지면 Renderer는 그 문서의 마지막 글자, 기록, 선택을 이름으로 맡아 둔다. 프로세스 안에서만 맡고 디스크에 쓰지 않는다.
    - **되찾기.** 편집기가 그 이름과 `Text`를 받고 `Text`가 맡아 둔 글자와 같으면 기록과 선택을 되찾는다. 글자가 다르면 맡아 둔 것을 버리고 새 문서로 연다. 이름이 바뀌면 글자가 같아도 다른 문서다(빈 파일 둘). 맞지 않는 기록으로 되돌리는 일은 없다.
    - **순서.** 이름과 `Text`는 한 묶음 안에서 어느 것이 먼저 와도 결과가 같다. 새 편집기를 만드는 것과 옛 편집기를 없애는 것도 그렇다.
    - **버전.** 되찾은 문서도 버전 0부터 시작한다. 되찾기는 글자를 바꾸지 않으므로 변경 이벤트가 없다. 선택은 바뀌면 보통처럼 알린다. 되찾은 뒤의 첫 글자는 앞의 타이핑과 한 단계로 합쳐지지 않는다.
    - **같은 이름의 편집기가 둘이면** 나중에 이름을 받은 쪽이 기록을 갖고, 앞의 편집기는 글자는 그대로이고 기록만 빈다.
    - **버리는 때.** 글자가 다를 때, 그리고 보이지 않는 문서가 64개 또는 글자와 기록을 합쳐 16 MiB를 넘을 때 가장 오래 안 보인 것부터 버린다(두 수는 제안값, 재지 않음). 글자는 UTF-16 단위마다 2바이트로 센다. [leader 승인] (darkpyonix leader, 2026-12-27, FR-38) 프로세스가 끝나면 모두 없어진다.
    1. 한 편집기에서 고친 문서를 다른 창의 편집기에 보이면 앞의 편집이 되돌려지고 다시 실행된다. 선택도 남는다(fr38_a_documents_history_follows_it_to_another_editor).
    2. 한 편집기에서 A를 고치고 B를 보였다가 A로 돌아오면 A의 기록이 남고, B에서 되돌리기는 A의 편집을 건드리지 않는다(fr38_a_document_shown_again_keeps_its_own_history).
    3. 그 사이 앱이 글자를 바꾸면 기록이 비고 되돌리기는 아무것도 하지 않는다(fr38_a_text_changed_in_between_drops_the_history).
    4. 이름과 `Text`, 만들기와 없애기의 순서를 바꿔도 결과가 같다(fr38_the_order_of_key_and_text_does_not_matter).
    5. 같은 이름의 편집기가 둘이면 나중 것만 되돌린다(fr38_the_last_editor_to_name_a_document_has_its_history).
    6. 한도를 넘으면 가장 오래 안 보인 문서의 기록부터 없어진다(fr38_the_oldest_hidden_history_goes_first).
    7. 이름이 없는 편집기는 지금과 같다(fr38_an_editor_without_a_document_key_keeps_todays_behaviour).
    8. `DocumentKey`가 속성 태그 280으로 왕복한다(fr38_document_key_round_trips).
32. **편집기의 오른쪽 버튼 메뉴 (이슈 #1301, [leader 승인] (darkpyonix leader, 2026-12-26, #1301)).** 데스크톱에서 편집기의 글을 오른쪽 버튼으로 누르면 편집기 자신의 텍스트 메뉴 하나가 뜬다. 33.1의 규칙을 그대로 따른다: 기본은 OS 메뉴이고, 앱이 표준 확장점을 덮어쓰면 앱의 것 하나이며, Linux는 디자인 시스템이 그린다. 새 API와 와이어는 없다.
    - **항목.** 잘라내기, 복사, 붙여넣기, 전체 선택이고 단축키와 같은 동작을 부른다. 대상은 편집기의 문서와 선택이다. 쓸 수 없는 항목은 입력란과 같은 규칙으로 보인다. 선택이 비면 잘라내기와 복사를, 클립보드에 글이 없으면 붙여넣기를 쓸 수 없다.
    - **선택.** 선택 안을 누르면 선택이 그대로이고, 밖을 누르면 캐럿이 그 자리로 간다. 메뉴 키와 Shift+F10은 캐럿 자리에서 같은 메뉴를 연다.
    - **하나만.** 편집기를 감싼 `SelectionContainer`나 페이지의 메뉴는 뜨지 않고, 페이지의 글은 선택되지 않는다. 거터를 누르면 텍스트 메뉴가 없다.
    - **앱의 메뉴.** `ContextMenu` 종류의 `CodePointer`를 Host가 소비하면 아무 메뉴도 뜨지 않고 선택도 그대로다(21번).
    - **닫기.** Escape와 바깥 누름이 메뉴를 닫고 포커스는 편집기에 남는다.
    1. 오른쪽 버튼, 전체 선택, 오른쪽 버튼, 복사 뒤 클립보드가 문서 전체다(fr38_the_editors_menu_copies_the_whole_document).
    2. `SelectionContainer` 안의 편집기에서 메뉴 요청이 하나이고 바깥 글의 선택이 없다(fr38_an_editor_in_a_selection_area_asks_for_one_menu).
    3. 선택 안을 누르면 선택이 남고, 밖을 누르면 캐럿이 옮겨진다(fr38_a_secondary_press_keeps_the_selection_it_lands_in).
    4. 빈 선택과 빈 클립보드에서 쓸 수 있는 항목이 입력란과 같다(fr38_the_editors_menu_enables_what_a_field_does).
    5. Host가 소비한 `ContextMenu`는 메뉴도 선택 변화도 만들지 않는다(fr38_a_consumed_context_menu_shows_none).
    6. Escape로 닫은 뒤 친 글자가 편집기에 들어간다. 실제 OS 메뉴는 화면에서 확인한다.

#### 38.9 추가 기능의 와이어 (소유자 승인 2026-10-25, 이슈 #30)

선택과 커서 이벤트, `SetSelection`과 `RevealRange`, 보이는 범위 이벤트, 포커스 이벤트, 접기, 거터 장식, IME 조합 신호를 한 번에 정합니다. 번호를 한꺼번에 잡아 다시 매기지 않게 하는 것이 이유입니다. 경계 진입점은 늘지 않고(PR-2), 레코드는 Rust 스키마에 정의하며 Kotlin 쪽 코덱은 codegen이 만듭니다(FR-7). 스키마 해시가 움직입니다. 38.1의 원칙은 그대로입니다. 커서, 선택, 스크롤, 접힘 상태는 Renderer의 것이고 Host는 알림을 받을 뿐입니다.

- 속성. 38.6의 100-109 블록에 3개가 남아 있어 그 뒤를 채우고, 모자라는 나머지는 15.2.2의 규칙대로 그다음 빈 블록(130-139)을 엽니다. 120-129는 FR-43과 FR-40이 쓰고 있습니다.

| 태그 | 속성 | 값 |
|---|---|---|
| 107 | `Folds` | 접을 수 있는 구간 레코드의 블롭 |
| 108 | `GutterDecorations` | 거터 장식 레코드의 블롭 |
| 109 | `OnSelectionChange` | 핸들러 id |
| 130 | `OnVisibleRangeChange` | 핸들러 id |
| 131 | `OnEditorFocusChange` | 핸들러 id |
| 132 | `OnFoldChange` | 핸들러 id |
| 133 | `OnCompositionChange` | 핸들러 id |

- 접을 수 있는 구간 레코드, 16바이트: `version: u32`, `start_line: u32`, `end_line: u32`, `collapsed: u32`(0 또는 1). 접히면 `start_line`만 남고 `start_line + 1`부터 `end_line`까지가 가려집니다.
- 거터 장식 레코드, 28바이트: `version: u32`, `line: u32`, `kind: u16`(`Dot=1`, `Bar=2`, `Glyph=3`), `color: u16`(`ColorRole`, 0이면 디자인 시스템이 고름), `id: u64`(0이면 누를 수 없음), `glyph: u32`(`Glyph`일 때의 유니코드 스칼라 값), 예약 `u32`.
- 명령(Mutation), 19 뒤에 덧붙입니다. 18과 19는 FR-41.2가 씁니다.

| 태그 | 명령 | 레코드 |
|---|---|---|
| 20 | `SetSelection` | 28바이트: 머리 4, `node_id: u32`, `base_version: u32`, `anchor_line`, `anchor_column`, `active_line`, `active_column`(각 `u32`) |
| 21 | `RevealRange` | 32바이트: 머리 4, `node_id: u32`, `base_version: u32`, `start_line`, `start_column`, `end_line`, `end_column`(각 `u32`), `align: u32`(`Nearest=1`, `Center=2`, `Top=3`) |
| 22 | `SetFolded` | 16바이트: 머리 4, `node_id: u32`, `start_line: u32`, `collapsed: u32` |

- 이벤트, FR-43이 가진 33 뒤에 덧붙입니다. 공통 머리 16바이트 뒤에 페이로드가 옵니다.

| 태그 | 이벤트 | 페이로드 |
|---|---|---|
| 34 | `SelectionChanged` | 36바이트: `version: u32`, `anchor_line`, `anchor_column`, `active_line`, `active_column`(각 `u32`, UTF-16 열) |
| 35 | `VisibleRangeChanged` | 28바이트: `version: u32`, `first_line: u32`, `last_line: u32`(보이는 줄, 접힌 줄은 건너뜀) |
| 36 | `EditorFocusChanged` | 24바이트: `focused: u32`(0 또는 1), 예약 `u32` |
| 37 | `FoldChanged` | 24바이트: `start_line: u32`, `collapsed: u32` |
| 38 | `CompositionChanged` | 24바이트: `composing: u32`(0 또는 1), 예약 `u32`. 조합 중인 글자는 싣지 않습니다 |

- `SelectionChanged`는 `CodeChanged`와 같은 버전 계열을 씁니다. 편집이 만든 커서 이동은 변경 이벤트 뒤에 오므로 Host는 선택을 항상 맞는 버전에 대해 읽습니다.
- `EditorFocusChanged`와 `CompositionChanged`의 값은 닫힌 두 값이고, 모르는 값은 `ProtocolError`입니다.
- `EventPayloadType`이 다섯 늘고, 나머지 모양은 기존 것을 씁니다.

#### 38.8 일정과 측정 약속 (2026-10-03)

**큰 파일과 Compose 텍스트 입력은 2026-10-10까지 재서 정합니다.** Compose의 `BasicTextField`(`TextFieldState`)는 텍스트 전체를 한 번에 배치합니다. 십만 줄을 그대로 넣으면 기준 7을 넘을 가능성이 큽니다. 줄마다 따로 입력란을 두면 줄을 넘는 선택과 IME가 깨집니다. 길은 셋이고 측정으로 고릅니다.

- (가) `BasicTextField` 하나에 보이는 줄 범위만 넣고, 스크롤 때 그 범위를 바꿈
- (나) 글자 그리기는 직접 하고, 입력만 Compose의 플랫폼 입력 세션에 붙임. 안정 API로 되는지 확인이 필요하고(NFR-6), 안 되면 어댑터 파일 하나로 격리하고 버전을 고정합니다
- (다) 십만 줄 기준을 낮춤. 이것은 SPEC 변경이고 소유자의 결정입니다. 측정이 (가)와 (나)를 모두 막는다고 보여도 기준은 스스로 내려가지 않습니다

어느 길이든 입력은 Compose의 플랫폼 텍스트 입력을 거칩니다(C5). 측정 수치는 이 절에 기록합니다.

일정:

- 2026-10-15 중간 산출물: 파일 하나 열기, 편집, 변경 이벤트, 저장 이벤트(기준 2, 6). 요청한 앱이 원격 파일시스템과 문서 동기화를 붙입니다.
- 2026-10-18: 장식 넷과 큰 파일(기준 3~5, 7, 8).
- 측정 결과가 (나)이면 10-15 산출물이 하루나 이틀 늦어질 수 있습니다.

비용: 위젯 태그 하나(43), 속성 일곱(100-106), 명령 하나(17), 이벤트 다섯(26-30), `EventPayloadType` 다섯. 디자인 시스템 규칙 일곱 벌에 편집기 모양(줄 번호 영역, 현재 줄, 밑줄 굵기). 측정 결과가 (나)이면 Renderer 쪽 텍스트 그리기 코드가 새로 생깁니다.

### FR-39 compose-rust 작성 API와 recomposition 런타임 (`Agreed`, 진행 중, 이슈 #23, #64)

> **현황(2026-11-21, [leader, 2026-11-21]).** 런타임과 작성 API가 develop에 있습니다. 슬롯 테이블 런타임은 `compose-rust/src/runtime/`(composer, state, effects, host, seam)에, `#[Composable]`과 호출 매크로는 `compose-rust/macros`에 있고, compose-rust는 `dioxus-*`에 의존하지 않습니다(`scripts/tests/core-has-no-dioxus.test.sh`).
>
> 위젯은 `compose-rust/src/ui/functions/`의 공개 함수와 같은 이름의 호출 매크로입니다. 그 함수들이 채우는 `*Scope` 빌더는 `compose-rust/src/ui/widgets.rs`에 `pub(crate)`로 남아 있어 공개 API에 없습니다. PR #906(`9ef0d722`)이 소유자의 빌더 제거 결정(2026-11-20, 39.5.1 아래)대로 그렇게 바꿨습니다. 함수 형태의 위젯은 v0.0.12에서 `ui::next` 모듈로 먼저 나왔고(`3ca9e223`), 같은 PR이 그것을 `ui`로 옮기면서 `ui::next`는 없어졌습니다. 저장소의 샘플, 크레이트의 테스트, 가이드와 README는 이 API로 쓰여 있습니다.
>
> FR-39는 `Agreed`로 남습니다. 남은 것은 39.4.8의 측정입니다(이슈 #23). 잰 값은 결과가 어떻든 39.4.8 옆에 그대로 적고 1.0을 냅니다(소유자 결정 2026-11-20, "측정값 그대로 적고 1.0 출시", [leader, 2026-11-21]). 10배 기준을 넘으면 그 값을 적는 변경에서 FR-39가 `Done`이 됩니다. 10배에 못 미치면 39.4.8의 9대로 FR-39는 잰 값과 함께 1.0에서 `Agreed`로 남습니다. 39.4.7은 소유자 결정으로 1.0 뒤의 FR-90으로 옮겼습니다. 기준별 증거는 다음과 같습니다.
> - 39.4.1 Dioxus 없이: `core-has-no-dioxus.test.sh`, `fr39_the_boundary_drives_a_runtime_that_is_not_dioxus`, `fr39_a_message_action_runs_without_dioxus`.
> - 39.4.2 건너뜀: `fr39_a_state_change_runs_only_the_scope_that_read_it`(Mutation은 `SetProp Text` 1건), `fr39_a_composable_whose_parameters_are_unchanged_is_skipped`, `fr39_a_static_string_parameter_is_compared_and_skipped`, `fr39_an_unchanged_frame_sends_nothing`.
> - 39.4.3 위치 기반 기억: `fr39_a_call_site_keeps_its_own_state_when_a_branch_before_it_disappears`, `fr39_a_shorter_loop_drops_the_iterations_it_lost_and_a_longer_one_starts_them_fresh`, `fr39_a_match_arm_that_changes_takes_its_state_with_it`, 대조군 `fr39_without_branch_groups_a_call_site_is_handed_another_ones_state`, `fr39_groups_close_on_return_continue_break_question_mark_and_unwind`, `fr39_a_keyed_item_that_moves_is_moved_and_keeps_what_it_remembered`.
> - 39.4.4 상태: `fr39_writes_from_a_worker_are_one_recomposition_on_the_next_frame`, `fr39_a_write_in_a_handler_is_recomposed_in_the_same_call`, `fr39_a_write_during_composition_waits_for_the_next_frame`, `fr39_work_handed_to_a_worker_resumes_on_the_ui_thread_and_recomposes`.
> - 39.4.5 effect: `fr39_effects_run_after_composition_restart_on_a_new_key_and_clean_up_when_they_leave`.
> - 39.4.6 같은 와이어: `fr39_a_composable_application_runs_through_the_unchanged_boundary`. 렌더러 아티팩트 하나가 두 경로를 그리는 것은 dioxus-compose의 CI가 같은 렌더러로 돌기 때문이고, 이 저장소에 그것을 묻는 시험은 없습니다.
> - 39.4.7 `rsx!`와 같은 표현력: FR-90으로 옮겼습니다. 소유자 결정으로 1.0 뒤에 확인합니다(2026-11-20).
> - 39.4.8 성능 10배: **판정 전.** 참고 측정, load 1.01: 2026-12-27에 Apple M1에서 fd30559b4를 쟀습니다. 기준 경로보다 p50은 기하평균 1.57배(목표 10배), p99는 1.55배(목표 5배) 빠릅니다. 열한 시나리오 모두 기준보다 빠르고, `long_list_scroll`의 p50이 4.63배로 가장 크며 나머지는 1.27배에서 1.97배입니다. `tab_switching`은 기준보다 레코드 15개(3401 대 3386)와 612바이트를 더 보내 레코드 규칙을 어깁니다. 부하 평균은 시작할 때 0.85였고 끝 무렵 1.01까지 올라 한도 1.0을 넘었으므로, 이 값으로 판정하지 않습니다. 다른 세션이 `fr39-measure.sh --verify`로 다시 재고, 부하 평균이 1.0 아래에 머문 그 값으로 판정합니다(39.4.8의 7, 8, 이슈 #23). 기록은 `compose-rust/benches/baseline.json`에 있습니다.
> - 39.5.1 함수 형태: `fr39_function_form_no_public_method_chains_outside_the_value_types`가 39.1의 값 타입 밖에 `self`를 받아 `Self`를 돌려주는 공개 메서드가 없음을, `fr39_function_form_every_widget_function_returns_nothing`이 공개 위젯 함수가 값을 돌려주지 않음을 확인합니다. `fr39_function_form_takes_every_argument_and_no_defaults`와 위젯 종류마다의 `fr39_function_form_*_composes_with_every_parameter`가 함수 형태로 모든 인자를 줍니다. 첫 검사는 지금 `compose-rust/src/ui` 아래의 파일만 읽어서, `ui`가 다른 파일에서 다시 내보내는 타입은 보지 않습니다.
> - 39.5.2에서 39.5.13: `fr39_call_macro_*`, `fr39_state_*`, `fr39_default_*` 시험과 `compose-rust/macros/tests/ui`의 trybuild 고정 출력이 증거입니다. 내용 클로저를 두 번 준 호출(`fail_content_twice`)과 const 제네릭, `impl Trait` 인자의 composable(`fr39_call_macro_limits_const_generics_and_impl_trait_are_inferred_like_the_function_form`)은 2026-11-20에 더했습니다.
>
> 이름 조회와 재전송 비용은 #65가 추적합니다.

**2026-10-03 소유자 결정(INTENT D2).** compose-rust는 Dioxus 없이 쓸 수 있는 자기 작성 API를 가집니다. 모양은 Compose이고, 그 아래는 슬롯 테이블 위의 recomposition 런타임입니다. dioxus-compose는 이 위에 얹힙니다. compose-rust 1.0.0(2026-11-28)의 범위입니다. 날짜는 2026-10-04 소유자 결정으로 2026-10-20에서 2026-11-14로 옮겼습니다. 창 코드를 포크로 옮기는 일이 끝나는 2026-10-31에 안정화 2주(하드웨어 확인, 동등성 테스트, 릴리스 후보)를 더한 날짜였습니다. 그 뒤 소유자가 2026-11-14에 2026-11-23으로, 2026-11-21에 2026-11-28로 옮겼습니다([leader, 2026-11-21]).

#### 39.1 모양

```rust
#[Composable]
fn Counter() {
    let count = remember(|| mutable_state_of(0));
    Column!(modifier = Modifier::new().fill_max_width(), {
        Text!(format!("{}", count.get()));
        Button!("+1", move || count.set(count.get() + 1));
    });
}

fn main() {
    compose_rust::launch(Counter);
}
```

2026-10-25 소유자 결정(이슈 #278)으로 호출 모양이 확정되었습니다. 예시의 `count`는 `Copy`라서 클로저에 `.clone()` 없이 들어갑니다(39.2.1의 상태 핸들). 소유자의 말은 다음과 같습니다.

> "빌더 체인은 별로라서 일반 함수로 만드는거도 지원을 하면서 매크로 방식도 지원했으면 좋겠는데 매크로로 하게 되면 모든 컴포저블에 대해서 매크로로 자동으로 되게 하는게 가능해?"

이 결정은 같은 날 앞서 이 절에 적었던 "속성이 많은 위젯은 빌더 체인을 유지한다"는 규칙을 대체합니다. 그 규칙은 틀린 기록이었습니다. 빌더 체인은 어떤 위젯에도 없습니다. 확정되는 것은 다음입니다.

1. **모든 composable은 일반 함수입니다.** 위젯(FR-15)도 사용자가 만든 composable도 인자를 전부 위치 인자로 받습니다. `Column(modifier, || { .. })`, `Button(label, on_click)`, `TextField(value, on_change, modifier, label, ..)`. 빌더 체인(`Button(..).on_click(..)`, `Column().modifier(..).content(..)`)은 없습니다. 속성이 많은 위젯도 마찬가지입니다. 함수 형태는 기본값을 받지 않으므로 모든 인자를 적습니다(39.1.3).
2. **매개변수 순서는 하나의 규칙을 따릅니다.** 필수 데이터, 이벤트 핸들러, `modifier`, 선택 매개변수(선언된 순서), 내용 클로저 순서이고, 내용 클로저는 항상 마지막입니다. Compose가 `modifier`를 필수 데이터 뒤의 첫 선택 매개변수로 두고 후행 람다를 마지막에 두는 관례와 같고, Rust에서도 클로저를 마지막 인자로 두면 읽기 좋습니다. 해당하는 종류가 없으면 그 칸은 건너뜁니다. 예: `Column(modifier, content)`, `TextField(value, on_change, modifier, label, single_line, ..)`.
3. **`#[Composable]`이 같은 이름의 호출 매크로도 만듭니다.** 함수와 매크로는 이름 공간이 달라서 `TextField(..)`와 `TextField!(..)`가 함께 있습니다. 사용자 composable에도 똑같이 적용되며, 위젯만의 특별 대우가 없습니다. 매크로 형태는 이름 있는 인자와 기본값을 받습니다(39.1.1, 39.1.2).
4. **기본값은 `#[default(expr)]`로 선언합니다.** 이 속성이 없는 매개변수는 필수입니다. 기본값은 매크로 형태에서만 적용됩니다.
5. **속성 이름은 `#[Composable]`입니다.** 함수 이름과 같은 PascalCase이고, 이름이 같은 호출 매크로와 한 덩어리로 읽힙니다. 2026-10-25에 소유자가 앞서 정한 `#[composable]`을 이 이름으로 바꿨습니다. 위젯 이름은 FR-15의 Compose 이름(PascalCase)을 그대로 씁니다.

**위젯의 매개변수와 실제 호출([leader, 2026-11-20, from the owner's builder-removal decision]).** 위젯은 속성이 많아서(`Text`는 열여섯, `TextField`는 서른 가까이) 모든 인자를 받는 함수 형태는 길고, 실제 코드는 매크로 형태로 씁니다. 위 예시가 매크로 형태인 이유입니다. 1번의 `Column(modifier, || { .. })`, `Button(label, on_click)`와 39.5.1의 `(modifier, content)`, `(label, on_click)`는 그 매개변수들의 **순서**이고, 매개변수 목록 전체가 아닙니다. 함수 형태는 39.1.3대로 모든 인자를 받습니다.

- **선언.** 위젯은 `#[Composable(widget)]`로 선언합니다. 호출 매크로와 그 문서는 다른 composable과 같이 만들고, 본문은 건드리지 않습니다. 위젯은 이미 자기 그룹을 열고 자기 노드를 쓰므로, 그룹을 하나 더 두거나 매개변수 비교를 감싸면 슬롯 테이블과 할당 수가 바뀝니다.
- **매개변수의 모양.** 빌더 메서드가 하던 일은 같은 이름의 매개변수가 합니다. 생성자 인자는 같은 자리의 필수 매개변수이고, 위젯의 주 핸들러(`Button`의 `on_click`, `Slider`의 `on_change`, `TextField`의 `on_value_change` 등)는 데이터 바로 뒤의 필수 `impl FnMut(..)`입니다. `modifier`의 기본값은 `Modifier::new()`입니다. "정하지 않음"이 와이어에서 값과 다른 속성(`font_size`, `color`, `spacing` 등)은 `impl Into<Option<T>>`(기본값 `None`)라서 `font_size = 14.0`처럼 값을 그대로 씁니다. 진짜 기본값이 있는 속성(`enabled`, `multiline`)은 `T`이고, 인자 없는 깃발 메서드(`bare()`)는 `bool`(기본 `false`), 인자가 여럿인 메서드(`range(min, max)`)는 튜플 하나입니다. 선택 핸들러와 슬롯(컨테이너의 `on_click`, `on_key_down`, `Scaffold`의 `top_bar`)은 `Option<impl FnMut(..)>`이고 기본값은 `None`입니다. 핸들러가 없는 것과 빈 핸들러는 와이어에서 다르기 때문입니다(`on_click`이 없는 컨테이너는 컨트롤이 아닙니다). `Some(..)` 안에서는 rustc가 클로저 인자 타입을 추론하지 않으므로, 인자가 있는 선택 핸들러는 `Some(move |event: KeyEvent| ..)`처럼 타입을 적습니다. `color_if` 같은 `Option`을 받는 쌍둥이 메서드는 `impl Into<Option<T>>`가 대신하므로 없습니다. 내용 클로저는 마지막의 `content`이고 기본값은 `|| {}`입니다.
- **빌더가 아닌 것([leader, 2026-11-21]).** 위젯 함수는 값을 돌려주지 않으므로 위젯에는 체인이 붙지 않습니다. 체인으로 만드는 타입은 위젯이나 창이나 Host에 인자로 넘기는 값입니다. Compose의 `Modifier`, `SpanStyle`과 같습니다. 예를 들면 `Modifier`, `TextSpans`, `Shadow`이고, 이것이 목록은 아닙니다. 그런 타입은 모두 39.5.1의 검사(`compose-rust/tests/fr39_no_builder_chains.rs`의 `fr39_function_form_no_public_method_chains_outside_the_value_types`)에 이름으로 적고, 이름마다 그 타입이 무엇인지 주석을 답니다. 그래서 새 타입을 더하는 것은 그 시험을 일부러 고치는 일이 되고, SPEC과 시험이 서로 어긋나지 않습니다. 그 시험은 `compose-rust/src/ui`만이 아니라 크레이트의 공개 표면 전체를 읽습니다. `ui`가 다른 파일에서 다시 내보내는 타입도 보기 위해서입니다. 핸들(`ScrollState::scroll_to`, `FocusHandle::request`)도 빌더 체인이 아니고 남습니다.
- **와이어는 바뀌지 않습니다.** 새 함수는 빌더와 같은 속성과 리스너 목록을 채우고, 스키마, 와이어, 렌더러는 그대로입니다. 지금 함수는 크레이트 안의 빌더(`pub(crate)`)를 채워서 씁니다([leader, 2026-11-21]). 빌더가 공개 API에 있던 동안은 위젯 종류마다 두 형태가 같은 바이트를 쓰는지 시험했습니다. 빌더가 공개 API에서 빠지면서 그 시험은 지웠습니다(`9ef0d722`). 비교할 공개 빌더가 없기 때문입니다. 지금 와이어의 내용은 호출 매크로로 옮긴 기능별 시험이 확인하고, 함수 형태와 매크로 형태가 같은 바이트를 쓰는 것은 `fr39_call_macro_layout_is_the_function_call`이 `Column`과 `Row`에 대해 확인합니다.

#### 39.1.1 호출 매크로

`#[Composable] fn Name(..)`은 함수를 그대로 두고, 같은 이름의 호출 매크로를 함께 내보냅니다. 예:

```rust
#[Composable]
fn TextField(
    value: String,
    on_change: impl Fn(String),
    modifier: Modifier,                       // 이름이 modifier이고 타입이 Modifier면 기본값 Modifier::new()
    #[default(|| {})] label: impl Fn(),
    #[default(false)] single_line: bool,
    #[default(|| {})] content: impl Fn(),
) { .. }

TextField(value, on_change, Modifier::new(), || Text("이름"), true, || {});      // 함수 형태
TextField!(value, on_change, label = || Text("이름"), single_line = true);       // 매크로 형태
```

**이름 붙이기.** 정의는 `#[macro_export]`가 붙은 숨은 이름(`#[doc(hidden)]`, `__compose_call_<Name>`)으로 크레이트 루트에 놓이고, 그 composable이 있는 모듈에서 `pub use`로 원래 이름(`Name`)으로 다시 내보냅니다. 속성 매크로가 만든 `macro_export`는 이름이 겹치지 않도록 숨은 이름이어야 하고, 사용자는 숨은 이름을 쓰지 않습니다. 가시성은 함수와 같습니다. 함수가 `pub`이면 매크로도 `pub use`이고, 크레이트 안에서만 보이면 `pub(crate) use`입니다. 그래서 `use ui::TextField;` 한 줄이 함수와 매크로를 함께 가져옵니다.

**인자 문법.** 매크로는 위치 인자를 앞에 두고, 그 뒤에 `이름 = 값`을 둡니다.

- **위치 접두사가 먼저, 이름 있는 인자가 뒤입니다.** 위치 인자는 39.1의 매개변수 순서대로 앞에서부터 채우고, 이름 있는 인자는 남은 매개변수를 순서와 상관없이 채웁니다. 이름 있는 인자 뒤에 위치 인자가 오면 컴파일 오류입니다.
- **필수 매개변수는 위치로든 이름으로든 반드시 줘야 합니다.** 빠지면 컴파일 오류이고, 메시지에 매개변수 이름이 들어갑니다(예: missing required argument value for TextField!).
- **모르는 이름은 컴파일 오류**이며 메시지에 그 이름과 쓸 수 있는 이름 목록이 들어갑니다.
- **같은 매개변수를 두 번 주면 컴파일 오류**입니다. 위치 인자로 채운 매개변수를 이름으로 또 주는 경우도 포함합니다.
- **호출 매크로의 오류는 잘못된 인자를 가리킵니다.** 위 컴파일 오류(없는 이름, 빠진 필수 인자, 중복 인자, 이름 뒤의 위치 인자, 너무 많은 위치 인자, `content`가 없는 함수의 뒤따르는 블록)는 호출하는 쪽의 잘못된 인자 토큰을 가리키고 `#[Composable]` 속성 줄을 가리키지 않습니다. 고칠 자리가 호출 자리이기 때문입니다. 빠진 필수 인자는 가리킬 토큰이 없으므로 인자 목록의 마지막 인자를 가리키고, 인자가 하나도 없으면 매크로 호출을 가리킵니다. `macro_rules!`는 괄호 안의 토큰만 받아서 닫는 구분자와 매크로 이름 토큰을 오류를 내는 쪽에 넘길 수 없기 때문입니다.
- **클로저는 보통의 식입니다.** `on_change = |s| state.set(s)`, `label = || Text("이름")`처럼 인자 자리에 그대로 씁니다. 매크로는 인자 식을 그대로 함수 호출로 넘기므로 클로저의 매개변수 타입은 함수 호출과 똑같이 매개변수의 `Fn` 바운드에서 추론됩니다. 매크로가 클로저를 감싸거나 복제하지 않습니다.
- **내용 클로저는 이름으로 주거나(`content = || { .. }`), 마지막에 중괄호 블록으로 줍니다.** `Column!(modifier = m, { Text("a"); })`처럼, 인자 목록의 맨 끝에 쉼표로 구분된 `{ .. }` 블록이 있으면 `|| { .. }`로 읽어 내용 클로저(마지막 매개변수)에 넣습니다. 내용 클로저가 이미 주어졌거나 함수에 내용 클로저가 없으면 컴파일 오류입니다.
- **평가 순서.** 인자 식은 쓴 순서가 아니라 매개변수 순서로 평가되고, 기본값 식은 그 매개변수 자리에서 평가됩니다. 매크로는 임시 변수를 만들지 않으므로 인자의 임시값 수명은 함수 호출의 것과 같습니다. 쓴 순서대로 평가하려면 인자를 먼저 `let`에 묶어야 하는데, 그러면 클로저가 함수 매개변수의 타입을 보지 못해 `|v| ..`의 `v` 같은 클로저 매개변수 타입을 추론하지 못합니다. 그래서 인자 식을 함수 호출 자리에 그대로 둡니다. Kotlin은 이름 있는 인자를 쓴 순서대로 평가하므로 이 점이 Compose와 다르고, 가이드에 그렇게 적습니다(소유자 승인 2026-10-25).

**위생.** 매크로는 호출자의 식을 호출자의 이름 공간에서 평가합니다. 매크로가 만드는 이름은 없으며(지역 변수 선언이 없음), `macro_rules!`의 위생에 기대어 호출자의 변수와 겹치지 않습니다. 기본값 식(`#[default(expr)]`)은 정의된 곳이 아니라 호출 위치에 펼쳐지므로 그 식이 쓰는 이름은 호출 위치에서 보여야 합니다. 그래서 기본값 식은 경로를 전부 적거나(`::compose_rust::Modifier::new()`) `$crate`로 해석되는 형태를 쓰도록 속성이 식을 정규화합니다.

**함수를 찾는 법.** 매크로는 `$crate`를 앞에 둔 절대 경로로 함수를 부르지 못합니다. 속성 매크로는 자신이 놓인 모듈 경로를 알 수 없기 때문입니다. 대신 매크로는 함수를 **자기 이름 그대로 호출 위치의 이름 공간에서** 부릅니다. 함수와 매크로가 한 `use`로 함께 들어오므로 정상적인 사용에서는 같은 함수를 가리킵니다. 이 방식의 한계는 `use ui::TextField as Field;`처럼 이름을 바꿔 가져오면 `Field!`가 `TextField`를 찾지 못한다는 것이고, 그때는 함수 형태(`Field(..)`)를 씁니다. 정의한 크레이트 안에서와 다른 크레이트에서 규칙이 같습니다. 정의한 크레이트 안에서는 `macro_expanded_macro_exports_accessed_by_absolute_paths` 린트가 절대 경로(`crate::__compose_call_Name`)를 막으므로 `pub use`는 모듈 상대 경로로 씁니다. 다른 크레이트에서는 `pub use`된 이름을 `use`로 가져옵니다. 구현이 이 린트와 충돌해서 이 방식이 동작하지 않으면 구현 PR이 멈추고 소유자에게 되묻습니다.

**매크로의 문서.** 생성된 매크로는 `#[doc]`을 달고 나옵니다. 내용은 함수 자신의 문서 텍스트에 이어, 매개변수마다 한 줄씩 선언 순서대로 이름, 타입, 기본값(`#[default]`의 식, `modifier`의 암묵 기본값 포함) 또는 `required`를 적은 목록입니다. rust-analyzer는 매크로를 가리켰을 때 매개변수를 펼쳐 보이지 않으므로, IDE의 호버가 서명을 보이게 하는 것은 이 문서뿐입니다. `pub use`로 다시 내보낸 이름에도 이 문서가 따라갑니다.

**함수 형태와 같은 호출입니다.** 매크로는 인자를 정리한 뒤 함수 한 번의 호출로 펼쳐지고, 중간 함수, 클로저 감싸기, 동적 디스패치, 할당을 더하지 않습니다. 그래서 실행 비용이 같습니다.

슬롯 그룹 키는 호출 위치가 아니라 불리는 함수에서 정해집니다([leader, 2026-11-21]).
- `#[Composable]`은 함수의 그룹 키를 컴파일 시점에 정합니다. 함수가 놓인 모듈 경로와 함수 이름(`concat!(module_path!(), "::", "Name")`)의 해시입니다(`compose-rust/macros/src/lib.rs`의 `key_expression`, `runtime::__private::call_site`).
- 본문 안의 분기 그룹은 같은 경로에 본문 안에서 차례로 매긴 번호를 더해 키를 정합니다.
- 한 부모 그룹 안에서 같은 키가 여러 번 나오면, 런타임이 그 키가 몇 번째로 나왔는지를 키에 섞어 구별합니다(`Composer::start_group`). 같은 composable을 나란히 두 번 부르는 경우입니다.
- 키에 호출 위치가 들어가지 않으므로, 같은 자리에서 함수 형태로 부르든 매크로 형태로 부르든 같은 그룹 키를 얻습니다. `macro_rules!` 안에서 불러도 마찬가지입니다.
- `#[track_caller]`의 `Location::caller()`를 쓰는 것은 `remember`뿐입니다. 해제된 핸들을 읽었을 때 패닉 메시지에 값을 만든 자리를 적기 위해서입니다(39.2.1의 2). 값이 놓이는 칸은 위치가 아니라 그룹 안의 순서로 정해집니다(39.2).

#### 39.1.2 기본값

- `#[default(expr)]`는 매개변수 하나에 붙고, 매크로 형태에서 그 매개변수가 빠졌을 때 `expr`이 인자가 됩니다. 속성이 없는 매개변수는 필수입니다.
- 이름이 `modifier`이고 타입이 `Modifier`인 매개변수는 `#[default]` 없이도 `Modifier::new()`가 기본값입니다. 다른 기본값을 주려면 `#[default(expr)]`를 씁니다.
- 기본값은 매크로 형태에만 있습니다. 함수 형태는 모든 인자를 받으며, 기본값을 쓰는 함수 호출은 없습니다.
- `expr`의 타입이 매개변수 타입에 맞지 않으면 일반 타입 오류입니다. 필수 매개변수가 기본값이 있는 매개변수 뒤에 올 수 있습니다. 위치 인자는 39.1의 순서로 채우므로 그 경우 기본값이 있는 매개변수는 이름으로 건너뜁니다.

#### 39.1.3 한계

- **`impl` 블록과 트레이트의 메서드에는 매크로가 없습니다.** `#[Composable]`을 메서드에 붙여도 함수 형태만 만들고, 호출 매크로를 만들지 않습니다. 메서드는 이름 공간에 독립된 이름이 없어 같은 이름의 매크로를 둘 수 없기 때문입니다.
- **이름을 바꿔 가져온 composable.** `use ui::TextField as Field;`처럼 다른 이름으로 가져오면 매크로 형태(`Field!`)는 쓸 수 없고 함수 형태(`Field(..)`)만 씁니다. 이유는 위의 "함수를 찾는 법"과 같습니다. 가이드에도 적습니다(소유자 승인 2026-10-25).
- **제네릭 composable.** 타입 매개변수와 const 제네릭은 인자에서 추론되는 한 매크로 형태에서도 함수 형태와 똑같이 동작합니다(`List!(items, row = |x| ..)`). 매크로는 인자를 그대로 넘기므로 추론 결과가 같습니다. 명시적 타입 인자(turbofish)는 매크로 형태에 쓸 수 없고, 필요하면 함수 형태(`List::<T>(..)`)를 씁니다. `#[default]`가 붙은 매개변수의 타입이 제네릭이면 기본값 식의 타입으로 추론됩니다. `None`처럼 타입을 정하지 못하는 기본값은 rustc의 추론 오류로 드러나며, 그런 매개변수는 구체 타입으로 선언하거나 필수로 둡니다.
- **`impl Trait` 인자.** 인자 위치의 `impl Fn(..)`, `impl Into<_>` 등은 함수 형태와 매크로 형태 모두 받습니다. `#[default(|| {})]`처럼 구체 타입을 만드는 기본값도 됩니다.
- **클로저의 소유권.** 매크로는 인자를 값으로 넘기며 복제하지 않습니다. `MutableState<T>`가 `Copy`이므로(39.2.1) `move` 클로저 여러 개와 내용 클로저가 같은 핸들을 `.clone()` 없이 씁니다. 두 형태가 같은 규칙을 따릅니다.
- **`dyn` 함수 포인터나 변수로 받은 composable 호출**은 매크로 대상이 아닙니다. 매크로는 이름으로 함수를 부릅니다.

- **composable은 함수입니다.** `#[Composable]` 속성이 본문에 그룹을 넣고, 사용자는 그룹도 키도 손으로 쓰지 않습니다. 분기, `match`, 반복문, 조기 `return`, `continue`, `break`, `?`, 되감기를 지나도 그룹이 맞게 닫힙니다(INTENT D2가 기록한 클로저 방식의 실패를 되풀이하지 않습니다).
- **이름은 Compose를 따릅니다.** Compose에 같은 개념이 있으면 그 이름을 Rust 관례(함수와 메서드는 snake_case, 위젯은 FR-15의 Compose 이름)로 옮깁니다. PR-7의 "Rust 공개 API는 Dioxus 관례" 행은 dioxus-compose 층에 대한 것이 됩니다.
- **위젯 어휘는 하나입니다.** FR-15의 위젯과 FR-13의 프리미티브, FR-10의 Modifier가 같은 스키마(FR-7)에서 나옵니다. compose-rust API를 위해 위젯이나 속성을 따로 정의하지 않습니다.

#### 39.2 런타임

- **diff가 없습니다.** 무엇이 바뀌었는지는 트리를 비교해서가 아니라, 바뀐 상태를 읽은 스코프를 다시 실행해서 압니다. 다시 실행된 스코프 안에서 인자가 이전과 같은 composable 호출은 건너뜁니다.
- **위치 기반 기억.** `remember`는 호출 자리(그룹 경로와 그 안의 순서)에 묶입니다. 반복문 안에서 항목의 정체성이 순서가 아니라 값에 묶여야 할 때 쓰는 키(Compose의 `key`)를 둡니다. 키가 있는 항목이 자리를 바꾸면 런타임은 노드를 지우고 다시 만들지 않고 이동을 내보냅니다.
- **상태.** 상태 객체를 읽은 스코프가 기록되고, 쓰면 그 스코프들이 무효가 됩니다. 한 프레임 안의 여러 쓰기는 한 번의 recomposition이 됩니다. 워커 스레드의 쓰기도 같은 상태 객체로 하며, Host가 내부적으로 프레임을 요청합니다. 사용자 코드는 경계 함수를 부르지 않습니다(PR-3).
- **effect.** composition이 적용된 뒤 실행되는 효과(Compose의 `SideEffect`), 키가 바뀌면 다시 시작하고 composition을 떠나면 취소되는 효과(`LaunchedEffect`), 떠날 때 정리하는 효과(`DisposableEffect`)를 둡니다. 이벤트 핸들러 안의 상태 쓰기는 recomposition을 부르고, recomposition 도중의 상태 쓰기는 다음 프레임으로 미뤄집니다.
- **UI 로컬 상태는 여전히 Kotlin에 있습니다(D5).** `TextField`는 비제어이고(FR-5), 스크롤, 포커스, 애니메이션 진행 상태는 Renderer가 가집니다. recomposition 런타임이 생겼다고 그것들이 Rust로 옮겨 오지 않습니다.

#### 39.2.1 상태 핸들

`mutable_state_of`가 돌려주는 `MutableState<T>`는 `Copy`입니다(2026-10-25 소유자 결정, 이슈 #278). 클로저로 옮길 때 `.clone()`을 쓰지 않습니다. 핸들은 값이 아니라 아레나 안의 자리를 가리키는 작은 값이고, 값은 composition이 소유합니다.

1. **소유와 해제.** 값은 composition의 아레나가 소유하고, 값을 만든 `remember` 호출의 슬롯 그룹이 가진 칸에 놓입니다. 핸들은 아레나 번호와 세대를 담습니다. 그 그룹이 composition에서 사라지면(분기가 닫힘, 키 있는 항목이 빠짐, 부모가 떠남) 값은 그 recomposition이 적용될 때 해제되고, 칸의 세대가 올라갑니다. 값의 `Drop`은 한 번 실행됩니다. 그룹이 같은 recomposition 안에서 다시 나타나면 같은 값을 유지합니다(Compose의 `remember`와 같음). 키 있는 항목의 재배치는 해제가 아니라 이동이라 값과 핸들이 그대로입니다.
2. **해제된 뒤의 사용.** 세대가 맞지 않는 핸들은 해제된 것으로 처리합니다. 화면이 사라진 뒤에 늦게 도착하는 콜백(네트워크 응답, 타이머)이 상태를 바꾸는 것은 정상적인 상황이고 Compose에서도 해가 없습니다. 그래서 쓰기는 조용히 버리고, 읽기는 프로그래머 오류로 봅니다.
   - `set`과 `update`는 아무 일도 하지 않습니다. 디버그 빌드에서는 핸들마다 한 번 경고 로그를 남기고, 릴리스 빌드에서는 남기지 않습니다.
   - `get`은 값을 돌려줄 수 없으므로 패닉합니다. 메시지에는 `Released`와 그 핸들을 만든 `remember`의 소스 위치(파일과 줄)가 들어갑니다. 값을 읽을 수 없는 자리를 기본값으로 메우지 않기 위해서입니다.
   - `try_get`, `try_set`, `try_update`는 `Err(StateError::Released)`를 돌려줍니다. 해제될 수 있는 쪽(워커 스레드 등)은 이것을 씁니다.
   - 이 패닉은 경계 입력이 잘못된 경우의 규칙(NFR-7, `ProtocolError`)과 다릅니다. NFR-7은 와이어로 들어온 잘못된 입력에 관한 것이고 프로그래머 오류에는 해당하지 않습니다.
   - 어느 경우에도 해제된 칸을 읽거나 쓰지 않고, 재사용된 칸을 다른 값으로 착각하지 않으며(세대 검사), 미정의 동작은 없습니다. 해제된 핸들을 읽어도 구독은 만들어지지 않습니다.
3. **워커 스레드.** `MutableState<T>`는 `T: Send`일 때 `Send + Sync`입니다. 워커 스레드는 핸들을 `move`로 가져가 `set`과 `update`를 부를 수 있고, 별도의 보내기용 핸들이 없습니다. 아레나는 쓰기를 잠금 안에서 적용하고, 쓰기는 값을 바꾼 뒤 그 상태를 읽은 스코프를 무효로 표시하고 Host가 내부적으로 프레임을 요청합니다. 워커의 쓰기는 UI 스레드가 다음 프레임 시작에 반영하고, 한 프레임 안의 여러 쓰기는 한 번의 recomposition이 됩니다. 워커에서 `get`은 잠금 안에서 현재 값을 복제해 돌려주며 구독을 만들지 않습니다(구독은 UI 스레드의 composition 안에서 읽을 때만 생깁니다). 워커는 경계 함수를 부르지 않습니다(PR-3). composition이 떠난 뒤의 워커 쓰기는 1번과 2번이 정한 대로 no-op입니다.
4. **같음.** 두 핸들은 같은 아레나 칸과 세대를 가리킬 때만 같습니다(`PartialEq`, `Eq`, `Hash`). 값이 같다는 뜻이 아닙니다. 핸들이 `Copy`이므로 소유 매개변수와 건너뛰기 비교(39.2)는 핸들을 값처럼 비교하며, 같은 핸들을 넘긴 composable 호출은 건너뜁니다.
5. **`.clone()`이 필요 없습니다.** 핸들을 `move` 클로저 여러 개와 자식 클로저에서 복제 없이 씁니다. `remember`는 `T: Clone`을 요구하는 현재 시그니처를 유지하고, `Copy`는 `Clone`이므로 그대로 동작합니다.

#### 39.3 경계

런타임이 내보내는 것은 지금과 같은 Mutation 레코드(PR-4)이고, 같은 배치 버퍼로 같은 경계 함수(PR-2)를 건너 같은 렌더러가 그립니다. 경계 진입점, 와이어 포맷, 스키마 해시, 렌더러 바이너리는 작성 모델 때문에 바뀌지 않습니다. 윈도잉(FR-8)과 스트리밍(FR-9)은 같은 레코드로 말합니다.

#### 39.4 수용 기준

1. **Dioxus 없이.** compose-rust만 의존하는 애플리케이션의 의존성 그래프(`cargo tree`)에 `dioxus-*` 크레이트가 없고, 그 애플리케이션이 데스크톱 창을 띄워 그리고 이벤트를 받습니다. compose-rust 크레이트 자체의 의존성에도 `dioxus-*`가 없습니다.
2. **변경되지 않은 그룹을 건너뜀.** 상태 하나를 바꾸면 그 상태를 읽은 스코프만 다시 실행되고, 형제와 부모의 본문은 실행되지 않습니다(실행 카운터로 확인). 인자가 같은 composable 호출은 본문이 실행되지 않습니다. Text 하나의 내용을 바꾸는 상호작용이 내보내는 Mutation은 `SetProp` 1건입니다(FR-4와 같은 기준).
3. **위치 기반 기억.** 분기가 사라지거나 다시 나타날 때, 반복이 줄거나 늘 때, `match` 갈래가 바뀔 때 각 호출 자리가 자기 값을 유지하고 남의 값을 받지 않습니다. 같은 컴포넌트를 평평한 오프셋으로 돌린 대조군이 실패하는 것을 테스트가 함께 보입니다. 조기 `return`, `continue`, `break`, `?`, 되감기 뒤에도 그룹이 맞게 닫힙니다. 키가 있는 항목의 재배치가 이동으로 나가고 항목의 `remember` 값이 따라갑니다.
4. **상태.** UI 스레드의 쓰기와 워커 스레드의 쓰기가 모두 다음 프레임에 반영되고, 한 프레임 안의 여러 쓰기가 recomposition 한 번이 됩니다. 사용자 코드에 경계 함수 호출이 없습니다.
5. **effect.** 적용 후 효과는 적용된 composition마다 한 번 실행되고, 키 있는 효과는 키가 바뀔 때 취소 후 다시 시작하며, composition을 떠난 스코프의 효과는 취소되고 정리 함수가 한 번 실행됩니다.
6. **같은 와이어, 같은 렌더러.** 경계 진입점과 스키마 해시가 바뀌지 않고, 체크인된 프로토콜 벡터가 그대로 통과하며, 같은 렌더러 아티팩트가 compose-rust 애플리케이션과 dioxus-compose 애플리케이션을 모두 그립니다.
7. **`rsx!`와 같은 표현력.** FR-90으로 옮겼습니다(소유자 결정 2026-11-20, [leader, 2026-11-21]). 뒤의 번호가 바뀌지 않도록 이 번호는 비워 둡니다.
8. **성능: Dioxus 경로보다 10배.** 소유자가 정한 목표이고, 측정이 숫자에 맞춰 바뀌지 않도록 아래 규칙을 함께 정합니다.

   > "나는 성능 목표 10배로 잡으면 하는데 니가 말한 측정 조건을 사기치는 경우가 발생할 수 있다는 우려에 동의해. 니가 잘 지시해봐 그러면" (2026-10-03)

   1. **시나리오는 구현 전에 고정합니다.** 벤치 시나리오를 구현보다 먼저 커밋하고, 그 뒤에 바꾸려면 소유자의 승인이 필요합니다. 두 묶음입니다. (a) 바뀐 동적 슬롯 수 1, 5, 17, 33, 65, 129의 스윕. (b) 샘플에 기록해 둔 실제 상호작용의 재생: 계산기 입력, todo 추가와 삭제, chat 스트리밍, 긴 목록의 스크롤과 윈도잉, 탭 전환. 벤치를 위해 만든 화면이나 한쪽에 유리하게 만든 화면은 넣지 않습니다.

      > **벤치의 Renderer 모델 정정(2026-11-22, [leader, 2026-11-22]).** 벤치가 Renderer의 노드 테이블 대신 쓰는 Rust 모델(`compose-rust/benches/fr39/scenarios`의 `Model`)이 이제 만들어졌지만 삽입되지 않은 노드를 루트로 둡니다. Renderer의 노드 테이블(`renderer/desktop/src/renderer/NodeTable.kt`)이 하는 그대로입니다. 만들어진 노드는 만든 순서대로 루트 목록에 들어가고, `Insert`나 `Move`가 부모 밑에 놓으면 그 목록에서 빠지며, `Remove`로 사라집니다. 노드 0 밑으로의 `Insert`는 같은 목록의 그 위치에 들어갑니다.
      >
      > 이전의 모델은 노드 0 밑에 `Insert`된 노드만 보았습니다. 고정한 Dioxus 경로는 최상위 노드를 만들기만 하고 삽입하지 않습니다. 그래서 모델에서는 그 경로의 화면이 비어 있었고, 비교는 첫 시나리오 `sweep_1`의 첫 클릭에서 멈췄습니다. 이 정정 전에는 고정한 기준선에 대해 측정이 한 번도 돌지 못했습니다. 이 정정은 시나리오 크레이트 안의 변경이지만 시나리오는 아닙니다. 시나리오와 판정 규칙은 바뀌지 않았습니다. 이 규칙은 기록을 더하지 않으므로 Mutation 수와 바이트 수를 세는 방식도 그대로입니다.
      >
      > 커밋은 `6d22f442`입니다. 규칙을 고정하는 테스트는 `fr39_model_keeps_a_created_never_inserted_node_as_a_root`, `fr39_model_orders_inferred_roots_by_creation_not_by_id`, `fr39_model_places_an_insert_under_the_root_among_the_inferred_roots`, `fr39_model_moves_an_inferred_root_under_the_parent_it_is_inserted_into`, `fr39_model_drops_an_inferred_root_on_remove`, `fr39_model_does_not_make_roots_of_nodes_created_and_inserted_elsewhere`, `fr39_model_shows_the_same_tree_whether_the_top_node_is_inserted_or_only_created`, `fr39_an_inferred_root_is_clickable_and_adds_no_record`입니다.

      > **후보 경로가 그리는 화면(2026-11-22, [leader, 2026-11-22]).** compose-rust 경로는 오늘 배포하는 샘플이 아니라, 시나리오를 고정할 때의 화면을 잽니다. 계산기, todo, chat, minimal 네 화면을 2026-11-13에 다시 그려지기 직전의 모습으로 벤치 안(`compose-rust/benches/fr39/screens`)에 고정 화면으로 두고, 오늘의 함수와 호출 매크로 형태로 옮겨 씁니다. 그 밑의 런타임은 오늘의 것입니다. 이 화면들은 벤치를 위해 새로 만든 화면이 아니라, 시나리오가 기록될 때의 샘플 화면 그대로입니다.
      >
      > 네 샘플은 2026-11-13에 디자인 참조를 따라 다시 그려졌습니다. todo의 "About" 버튼은 메뉴 안으로 들어갔고, minimal의 Panels, Colour, Parts 탭은 없어졌습니다. 그래서 오늘의 샘플은 고정한 Dioxus 경로가 만드는 트리를 더 이상 만들지 않고, 시나리오가 누르는 컨트롤도 없습니다. 비교는 양쪽이 같은 화면을 그릴 때만 성립하므로, 고정 화면은 기준선의 `rsx!` 화면과 같은 트리를 만들도록 맞추었고, 10월의 compose-rust 화면과 기준선이 다른 곳에서는 기준선을 따랐습니다. 각 파일의 머리말이 어느 커밋에서 왔는지와 기준선을 따른 곳을 적습니다.
      >
      > 시나리오는 하나도 바뀌지 않았습니다. 판정 규칙과 기준선도 그대로입니다. 그래서 이 측정의 숫자는 작성 경로와 런타임을 말하고, 오늘 샘플 화면의 성능을 말하지 않습니다. 이것을 지키는 검사는 `scripts/tests/fr39-bench-screens.test.sh`의 `fr39_bench_screens_candidate_uses_no_shipped_sample`, `fr39_bench_screens_say_where_they_came_from`, `fr39_bench_screens_have_no_builder_chains`이고, 고정 화면이 시나리오의 모든 단계에 답하는 것은 `fr39_screen_calculator_answers_every_step_of_calculator_input`, `fr39_screen_todo_answers_every_step_of_todo_add_delete`, `fr39_screen_todo_answers_every_step_of_long_list_scroll`, `fr39_screen_chat_answers_every_step_of_chat_streaming`, `fr39_screen_minimal_answers_every_step_of_tab_switching`이 확인합니다.
   2. **같은 결과일 때만 셉니다.** 측정을 실행할 때마다 두 경로가 Renderer 쪽에 같은 노드 트리를 만드는지 확인하고, 다르면 그 측정은 무효입니다. 내보낸 Mutation 수와 바이트 수를 함께 기록하며, compose-rust 경로가 Dioxus 경로보다 많으면 안 됩니다.
   3. **일을 옮겨서 얻은 숫자는 세지 않습니다.** Host 시간(핸들러, recomposition, 배치 인코딩)과 함께 Renderer 적용 시간과 프레임 전체 시간을 잽니다. Host에서 줄어든 만큼 Renderer나 다른 스레드로 일이 넘어갔다면 그만큼 실패입니다. 워커 스레드, 지연 처리, 캐시 예열로 측정 구간 밖에 일을 빼는 것도 금지합니다.
   4. **기준선을 건드리지 않습니다.** Dioxus 경로는 측정을 시작한 시점의 커밋으로 고정하고, 비교할 때마다 같은 날, 같은 기계, 같은 빌드 프로필(release, 같은 플래그)로 나란히 잽니다. 기준선 쪽 코드가 바뀌면 그 측정 묶음 전체를 다시 잽니다.
   5. **벤치 전용 경로가 없습니다.** 측정은 공개 API로만 합니다. 런타임에 `cfg(bench)`, 벤치를 감지하는 분기, 측정 전용 플래그가 없어야 하고, 이것을 확인하는 검사가 CI에 있습니다.
   6. **판정.** 목표는 (a)와 (b)의 모든 시나리오에 걸쳐 p50 배수의 기하평균 10배 이상, p99 배수의 기하평균 5배 이상입니다. 최소선으로, 어느 시나리오도 Dioxus 경로보다 느리면 안 됩니다. §5.1의 절대 기준(일반 상호작용 0.5ms, 스트리밍 프레임 1ms, 인코딩 할당 0회, 반복해도 늘지 않는 메모리)은 그대로입니다. 시나리오별 배수를 전부 표로 남기고, 평균만 보고하지 않습니다.
   7. **실행 조건을 기록합니다.** 기계, 부하 평균, 반복 횟수, 워밍업 횟수, 시나리오마다 p50, p99, 최대값과 원시 데이터의 경로를 `benches/baseline.json`에 남깁니다. 부하 평균이 높을 때 잰 값은 그 사실과 함께 기록하고, 판정에는 한가한 기계에서 잰 값을 씁니다.
   8. **결과는 그대로 보고합니다.** 10배에 못 미치면 실측 배수를 그대로 보고합니다. 목표를 맞추려고 시나리오, 지표, 판정 방법을 바꾸는 것은 금지입니다. 이 기준을 `Done`으로 표시하는 것은 측정한 쪽이 아니라, 다른 세션이 같은 벤치를 다시 돌려 같은 결과를 확인한 뒤입니다.
   9. **10배에 못 미칠 때(소유자, 2026-11-20).** 잰 배수를 이 항목과 릴리스 노트에 그대로 적고 1.0을 냅니다. 이것은 기준을 낮추는 것이 아닙니다. 이 기준은 `Done`이 되지 않고 잰 값과 함께 남습니다.

#### 39.5 호출 모양과 상태 핸들의 수용 기준

1. **함수 형태.** 모든 위젯이 위치 인자 함수로 불리고, 빌더 체인 메서드(`.on_click(..)`, `.modifier(..)`, `.content(..)`)가 공개 API에 없습니다. 위치 인자 순서가 39.1의 규칙(필수 데이터, 핸들러, `modifier`, 선택, 내용)을 따르고, `Column`, `Row`, `Box`, `LazyColumn`, `LazyRow`는 `(modifier, content)`, `Button`은 `(label, on_click)` 순서입니다. 이름 패턴 `fr39_function_form_*`.
   - 소유자 결정(2026-11-20): 이 기준은 그대로이고, develop의 위젯 빌더(`TextScope`, `ButtonScope` 같은 `*Scope`의 `.on_click(..)`, `.modifier(..)`, `.content(..)` 등)를 1.0 전에 없애서 맞춥니다. 이날부터 새 위젯 옵션은 빌더 메서드가 아니라 함수 형태의 매개변수로 더합니다. 빌더 체인이 아닌 값 타입과 핸들은 39.1의 "빌더가 아닌 것"에 있습니다. 확인: 공개 `ui`의 PascalCase 함수는 값을 돌려주지 않고, 그 목록의 값 타입 밖에서 `self`를 받아 `Self`를 돌려주는 공개 메서드가 없습니다(이름 패턴 `fr39_function_form_*`).
2. **호출 매크로와 함수의 동치.** 모든 `#[Composable]`(위젯과 사용자 composable)에 같은 이름의 호출 매크로가 있고, 매크로 형태와 함수 형태가 같은 Mutation과 같은 슬롯 그룹 키를 만듭니다. 같은 호출 자리에서 두 형태가 같은 그룹 키를 얻는 것을 확인합니다. 이름 패턴 `fr39_call_macro_*`.
3. **`Copy` 핸들.** `MutableState<T>`가 `Copy`입니다(컴파일 시점 확인). 한 핸들을 `.clone()` 없이 `move` 클로저 둘에 넘기는 코드가 컴파일되고, 둘 다 같은 값을 바꿉니다. 이름 패턴 `fr39_state_handle_is_copy_*`.
4. **해제.** 그룹이 사라진 recomposition이 적용된 뒤 값의 `Drop`이 한 번 실행됩니다. 같은 recomposition 안에서 다시 나타난 그룹과 키 있는 항목의 이동은 값을 유지합니다. 이름 패턴 `fr39_state_released_*`.
5. **해제된 뒤의 사용.** 해제된 핸들의 `set`과 `update`는 아무 일도 하지 않고 다른 상태와 화면을 바꾸지 않습니다(fr39_state_use_after_release_set_is_a_no_op). 디버그 빌드에서 경고 로그가 핸들마다 정확히 한 번 나옵니다(fr39_state_use_after_release_warns_once_in_debug). `get`은 패닉하고 메시지에 `Released`와 `remember`의 파일과 줄이 들어 있습니다(fr39_state_use_after_release_get_panics_with_the_creation_site). `try_get`, `try_set`, `try_update`는 `StateError::Released`를 돌려줍니다(fr39_state_use_after_release_try_returns_released). 칸이 다른 값에 재사용된 뒤에도 옛 핸들이 새 값을 읽거나 쓰지 못합니다(fr39_state_use_after_release_does_not_reach_a_reused_slot).
6. **워커 스레드.** `MutableState<i32>`가 `Send + Sync`입니다(컴파일 시점 확인). 워커 스레드의 쓰기가 다음 프레임에 반영되고, 한 프레임 안의 UI 쓰기와 워커 쓰기가 recomposition 한 번이 되며, composition이 떠난 뒤의 워커 쓰기가 오류 없이 무시됩니다. 이름 패턴 `fr39_state_worker_*`.
7. **같음.** 같은 칸의 핸들 복사본은 같고, 값이 같은 서로 다른 상태의 핸들은 같지 않습니다. 이름 패턴 `fr39_state_handle_identity_*`.

8. **호출 매크로의 인자 규칙.** 위치 접두사 뒤에 이름 있는 인자가 순서와 무관하게 들어갑니다. 기본값이 있는 인자를 생략할 수 있고, 후행 `{ .. }` 블록과 `content = || { .. }`가 같은 호출입니다. 인자 식은 매개변수 순서로 평가됩니다. 이름 패턴 `fr39_call_macro_args_*`.
9. **호출 매크로의 컴파일 오류.** `trybuild`로 다음 각각이 컴파일에 실패하고 메시지가 해당 매개변수 이름을 포함합니다. 모르는 이름, 필수 인자 빠짐, 같은 인자를 두 번(위치와 이름의 중복 포함), 이름 있는 인자 뒤의 위치 인자, 내용 클로저를 두 번 줌, 내용 클로저가 없는 함수에 후행 블록. 각 오류의 주 스팬은 호출 자리의 잘못된 인자 토큰(빠진 필수 인자는 마지막 인자)이고 `#[Composable]` 줄이 아니며, trybuild의 `.stderr`로 확인합니다. 인자가 하나도 없는 호출만 다릅니다 `[leader, 2026-11-21]`. 이때 메시지는 빠진 매개변수와 매크로의 이름을 말하고 그 호출을 오류가 나온 매크로 호출로 보여 주지만, 주 스팬은 `#[Composable]` 줄에 놓입니다. 인자가 없으면 호출한 쪽의 토큰이 검사에 하나도 닿지 않고, stable Rust는 매크로에게 자기 호출의 스팬을 주지 않기 때문입니다(`fail_no_arguments`). 매크로 크레이트(`compose-rust/macros`)에 `trybuild`를 dev-dependency로 더하고, 실패 사례와 기대 출력은 `compose-rust/macros/tests/ui/`에 두며, 기대 출력은 Rust 버전 하나에 고정합니다. 그 버전은 `.github/workflows/test.yml` 맨 위의 `RUST_TOOLCHAIN` 한 줄이 정하고, `stable`처럼 움직이는 이름은 쓰지 않습니다. rustc의 오류 문장이 릴리스마다 달라지기 때문입니다. 버전을 올릴 때는 그 줄을 바꾸고, 새 버전에서 `TRYBUILD=overwrite`로 사례를 다시 돌린 뒤, 바뀐 `.stderr`를 하나씩 읽어 같은 변경에 넣습니다 `[leader, 2026-11-21]`. 이름 패턴 `fr39_call_macro_compile_fail_*`.
10. **기본값.** `#[default(expr)]`가 없는 매개변수가 필수이고, `modifier`의 기본값이 `Modifier::new()`이며, 기본값이 매크로 형태에서만 적용되고 함수 형태는 모든 인자를 받습니다. 기본값 식이 호출 위치에서 평가됩니다. 이름 패턴 `fr39_default_*`.
11. **한계의 확인.** 제네릭(타입 인자 추론, const 제네릭)과 `impl Trait` 인자의 composable을 매크로 형태로 부를 수 있고, 메서드에 붙은 `#[Composable]`은 함수 형태만 만듭니다. 이름을 바꿔 가져온 경우 매크로가 컴파일 오류를 내는 것을 `trybuild`로 확인합니다. 이름 패턴 `fr39_call_macro_limits_*`.
12. **생성 비용 없음.** 같은 호출의 함수 형태와 매크로 형태가 같은 함수 호출로 펼쳐지는 것(`cargo expand` 출력 비교 또는 호출 수 확인)을 보입니다. 이름 패턴 `fr39_call_macro_expands_*`.

13. **매크로 문서.** 생성된 매크로의 `#[doc]`에 함수의 문서 텍스트가 들어 있고, 모든 매개변수가 선언 순서대로 이름, 타입, 기본값 또는 `required`와 함께 나옵니다. 매크로 확장 테스트나 rustdoc JSON으로 확인합니다. 이름 패턴 `fr39_call_macro_doc_*`.

위 이름 패턴은 구현과 함께 실제 테스트 이름으로 바뀝니다. 구현은 들어왔습니다([leader, 2026-11-21]). 실제 테스트 이름을 적은 것은 아직 39.5.5뿐이고, 나머지 기준의 실제 이름은 FR-39 머리의 현황에 있습니다. 39.5.8의 `fr39_call_macro_args_*`처럼 그 패턴으로 시작하는 테스트가 없는 것도 있습니다. 39.5의 기준은 FR-39와 함께 `Agreed`입니다.

#### 39.6 이행

이 변경은 공개 API를 바꾸므로 compose-rust 1.0.0(2026-11-28, 소유자 2026-11-21) 전에, 한 릴리스 안에서 함께 끝냅니다(이슈 #278). 샘플 12개, 크레이트의 테스트, 가이드(`docs/guide/`의 영어와 한국어)와 README 예시가 같은 릴리스에서 새 모양으로 옮겨 갑니다. 속성 이름이 `#[composable]`에서 `#[Composable]`로 바뀌는 것도 같은 이행에 들어갑니다. 1.0.0 전이므로 옛 호출 모양(빌더 체인)과 옛 속성 이름의 별칭을 두지 않습니다. dioxus-compose 어댑터는 `#[Composable]`과 이 호출 모양을 쓰지 않으므로 영향이 없을 것으로 봅니다. 이것은 확인이 필요한 항목이고, 상태 핸들 구현(`Copy` 핸들)의 PR에서 확인합니다.

### FR-92 `WebView`: 창 안의 웹 콘텐츠 위젯 (`Agreed`, 포크 #332, PR #1127, [owner, 2026-12-04], [leader, 2026-12-04])

> **출처.** 소유자 2026-11-27(INTENT C1): "UI 구현을 웹뷰로 하면 안된다는거지 웹뷰가 없어도 된다는 말이 아니잖아", 그리고 웹뷰 호스트는 "extended에 있어야지. 그리고 그걸 compose-rust랑 dioxus-compose에 넣어야지". 포크의 설계는 `extended/window/docs/webview-host.md`(포크 이슈 #332)이고, API는 포크 PR #333(`org.thisisthepy.compose.window`의 `WebViewHost`, macOS 백엔드), #335(Windows 백엔드), #341(Linux 백엔드와 데스크톱 백엔드가 함께 쓰는 `NativeWebViewHost`), #344, #345(iOS와 GraalVM 경로), #347(Android 백엔드)에 있다. 여섯 PR은 #333부터 차례로 쌓인 한 줄이고 서로를 대신하지 않는다. 허용할 출처 목록은 포크 이슈 #357, `file://` 폴더는 포크 이슈 #359가 맡는다. Kotlin/Native에서는 `AppleWebViewHost`(macOS, iOS), `WindowsWebViewHost`, `LinuxWebViewHost`가 모두 `NativeWebViewHost`이고, GraalVM에서는 `GraalWebViewHost` 하나가 모든 OS를 맡는다. 각 OS 이미지의 링크 줄은 포크의 `extended/window/graalvm/graalvm-webview/README.md`에 있다. 이 항목은 compose-rust 쪽 위젯의 규칙만 정하고, dioxus-compose의 `<webview>` 요소(dioxus-compose FR-92, 초안 PR #318)는 이 와이어를 쓴다. 코드는 아직 없다.
>
> **합의(2026-12-04).** 소유자: `WebView`는 모든 대상에 있다. 웹, iOS, Android도 1.0의 수용 범위다. 휴대폰에도 PWA가 설치되기 때문이다. 웹은 대체 내용만 그리지 않고 진짜 `<iframe>`을 FR-81의 Web 자리에 놓는다(INTENT C1). 리더가 2026-11-29에 정한 것: Cargo 기능 `webview`(기본 꺼짐), Linux는 X11과 XEmbed. 리더가 2026-12-04에 정한 것: 초안의 열린 질문들의 답이고, 아래 각 줄에 들어 있다.

창 안의 한 사각형에 OS 웹뷰를 놓는 위젯이다. VS Code Web 세션(Ember의 `ember/ide-webview`, Ember INTENT D58), 플러그인의 웹 페이지, 문서 미리보기, 로그인 페이지처럼 **앱이 만들지 않은 웹 콘텐츠**를 보이는 자리다. 앱의 UI를 HTML로 짜는 자리가 아니다(C1). 탭, 방문 기록 화면, 다운로드 같은 브라우저 기능도 없다. 필요한 앱이 Compose로 만든다.

- **FR-81 위에 선다.** 배치, 조상의 클립, 위에 뜬 오버레이(메뉴, 팝오버, 다이얼로그, 시트)의 구멍, 겹침 순서, 숨김, 포커스 사건은 FR-81의 `NativeView` 자리가 이미 한다. FR-81에서는 Host가 만든 뷰를 받았지만, `WebView`에서는 **Renderer가 뷰를 만들고** 그 핸들을 같은 자리에 붙인다. 핸들은 경계를 건너지 않는다. 그래서 FR-81의 배치, 입력, 포커스 규칙(같은 프레임에 따라 움직임, 구멍 안의 입력은 장면의 것, 키와 IME는 포커스를 가진 쪽의 것)이 그대로 적용된다.
- **플랫폼별 웹뷰.** 아래 표와 같다. 뷰를 만드는 코드는 포크의 창 모듈에 백엔드마다 하나씩 있다: `extended/window/apple-webview`(`AppleWebViewHost`, macOS와 iOS, 포크 PR #333, #344), `extended/window/windows-webview`(`WindowsWebViewHost`, #335), `extended/window/linux-webview`(`LinuxWebViewHost`, #341), `extended/window/graalvm/graalvm-webview`(`GraalWebViewHost`, #345), `extended/window/android-webview`(`AndroidWebViewHost`, `android.webkit.WebView`, #347). 공통 API(`WebViewHost`, `NativeWebViewHost`, `WebViewBridge`, `WebViewOrigins`)는 `extended/window/common`에 있다. 웹 대상의 `<iframe>`은 Renderer의 Kotlin/Wasm이 DOM에 직접 만든다. 이 저장소에는 Renderer의 연결 코드만 둔다(AGENTS.md의 포크 규칙).
- **Cargo 기능 `webview`, 기본 꺼짐(NFR-2).** 와이어(위젯, 속성, 이벤트, 명령, 열거형)는 기능과 상관없이 모든 빌드에 늘 있다. 스키마 해시가 하나여야 Host와 Renderer가 기능 조합마다 어긋나지 않기 때문이다. 기능 `webview` 뒤에 있는 것은 Rust의 작성 API뿐이다. `WebView` 위젯의 Rust API, Renderer의 연결 코드, 포크의 웹뷰 모듈(`apple-webview`, `windows-webview`, `linux-webview`, `graalvm-webview`, `android-webview`)은 앱이 이 기능을 켤 때만 빌드되고 링크된다. 그래서 렌더러 릴리스 자산은 데스크톱 OS마다 두 벌(웹뷰 있음, 없음)이고, Host의 빌드 스크립트가 기능 `webview`에 따라 하나를 고른다. 웹뷰 모듈을 늘 링크하고 늦게 불러오기만 하는 한 벌로는 기준 2(기호도 참조도 없음)를 지킬 수 없기 때문이다. 기능을 켜지 않은 앱의 실행 파일에는 웹뷰 코드도 웹뷰 라이브러리 참조도 없다. 기능을 켠 앱도 웹뷰 라이브러리와 런타임(WebView2 로더, WebKitGTK, macOS의 WebKit 프레임워크)은 첫 `WebView` 노드가 만들어질 때 불러온다(Linux는 `dlopen`). 기능을 켰을 때 실행 파일이 늘어나는 크기는 측정해 이 항목에 적는다. iOS와 Android는 앱 패키지 하나에 들어가므로 자산을 나누지 않고, 기능이 꺼지면 연결 코드를 컴파일하지 않는다. 웹은 `<iframe>`이 브라우저의 것이라 불러올 라이브러리가 없다.
- **만들기는 비동기다.** WebView2는 만드는 데 몇십 ms가 걸리고 결과를 콜백으로 준다. 뷰가 준비되기 전과, 웹뷰를 쓸 수 없을 때, 그리고 웹 콘텐츠 프로세스가 죽은 뒤에는 노드의 **대체 내용 슬롯**(자식들)을 Compose로 그린다. 앱이 대체 내용을 주지 않으면 빈 사각형이다. 포크의 `WebViewHost.availability`가 `Unavailable(reason)`이거나 만들기가 실패하면(`onFailed`) `WebViewUnavailable` 이벤트가 노드마다 한 번 온다. 페이로드는 이유 문자열 하나다(FR-53의 `WindowUnavailable`과 같은 모양). 이유는 없는 라이브러리나 런타임의 이름, 또는 실패 내용이다. XWayland 없는 Wayland 세션의 이유는 `"Wayland session without XWayland"`다(FR-81과 같은 처지). 뷰가 준비되면(`onReady`, 언제나 만들기 호출이 돌아온 뒤) 대체 내용 대신 뷰가 보인다.
- **속성.** 내용은 `url` 하나, 또는 `html`과 선택적 `base_url`이다. `url`이나 `html`이 바뀌면 다시 불러온다. 다음 속성은 **만들 때 읽고, 바뀌면 뷰를 다시 만든다**: 개발자 도구 `dev_tools`, 쿠키와 저장소를 둘 `profile`(이름 하나, 경로는 Renderer가 앱의 데이터 폴더 아래에 정한다; 비면 임시), 문서 시작 스크립트 `document_start_scripts`, 사용자 에이전트 접미사 `user_agent_suffix`, 앱이 답하는 스킴 이름 `schemes`(`app`, `ember` 등), 앱의 출처로 칠 출처 목록 `allowed_origins`(설정한 `url`의 출처와 앱 스킴은 늘 들어간다), `file://`을 허용할 폴더 하나 `file_root`(절대 경로; 비면 `file://`은 막힌다). 다시 만들면 페이지 상태가 사라지므로, Host는 그런 변경이 처음 일어난 노드마다 한 번 디버그 경고를 로그에 남긴다. 투명한 바탕은 없다. macOS에 공개 API가 없어 포크가 넣지 않았다.
- **개발자 도구.** Host가 정한다. Rust 프로필이 `debug_assertions`를 끈 빌드(릴리스)에서 Host는 `dev_tools`에 늘 거짓을 보내고, Renderer는 받은 값을 그대로 따른다. Renderer는 Rust 프로필을 볼 수 없으므로 판단하지 않는다.
- **이벤트(페이지에서 Host로).** `WebNavigationStarting`(주 프레임 이동, URL과 사용자가 시작했는지; 핸들러가 소비하면 막는다, FR-12의 동기 반환값), `WebNewWindowRequested`(URL; 어느 백엔드도 새 창을 열지 않으므로 알림이다. 앱이 시스템 브라우저로 열 수 있다), `WebLoadFinished`(URL, 성공 여부), `WebTitleChanged`, `WebMessage`(페이지가 보낸 JSON 문자열), `WebResourceRequested`(앱 스킴 요청: 요청 번호, URL, 메서드, 헤더, 본문), `WebResourceCancelled`(요청 번호), `WebScriptResult`(요청 번호, 결과 JSON 또는 오류), `WebFocusLeaving`(Tab이나 Shift+Tab으로 페이지의 끝을 지남, 방향), `WebProcessGone`(이유), `WebViewUnavailable`(이유). 포커스가 들고 나는 것은 FR-81의 `NativeViewFocus`(이벤트 62, 핸들러 속성 191)다.
- **명령(Host에서 페이지로).** 손잡이 `WebViewHandle`(`use_web_view_handle()`, FR-5의 `TextFieldHandle`과 같은 모양)이 `post_message(json)`, `evaluate_javascript(script) -> 요청 번호`, `reload`, `stop`, `go_back`, `go_forward`, `set_zoom`, `focus`를 준다. 각각 명령 레코드 하나로 같은 노드에 간다. `focus`는 FR-81의 `FocusNativeView`(명령 38)다.
- **자원 요청의 답.** 앱 스킴 요청의 답은 `answer_resource(요청 번호, 상태, MIME, 헤더, 바이트)`, 실패는 `fail_resource(요청 번호)`다. 실패는 페이지에 네트워크 오류로 보인다(포크의 `WebResourceReply.fail()`).
  - **워커 스레드.** 응답자(`WebResourceResponder`)는 `Send`이고 워커 스레드에서 답할 수 있다(PR-3: 파일 읽기 같은 I/O는 워커의 일이다). 경계 호출은 UI 스레드에서만 일어난다(PR-1). 그래서 워커의 답은 Host가 쥐고 있다가 다음 프레임의 배치에 명령 레코드로 쓰고, 답을 쥐는 순간 프레임을 요청한다. 워커가 경계 함수를 부르는 일은 없다.
  - **본문 크기.** 레코드 안에 바로 담는 내용은 프로토콜 레코드의 한도까지다. 레코드 길이가 `u16`이므로 한 레코드에는 65,532바이트까지 들어간다. 그보다 큰 것은 방향과 상관없이 자산 경로로 간다: 자원 답의 본문, `post_message`의 메시지, 실행할 JavaScript, 페이지에서 오는 메시지 모두 그렇다. 큰 바이트는 `AssetKind` 7 `Bytes`(가공하지 않은 바이트)로 등록되고, 레코드는 내용 대신 자산 id를 싣는다. 명령 45 `WebPostMessage`, 46 `WebEvaluateJavascript`, 47 `WebAnswerResource`의 `flags`는 비트 0이 켜지면 내용 대신 자산 id다. 명령에서는 Host가 자산을 등록하고(`RegisterAsset`) 명령이 적용된 뒤 해제한다. 이벤트에는 자산 id가 없다. 자산은 Host에서 Renderer로만 가고, Host가 Renderer의 바이트를 읽는 경계 함수는 없기 때문이다. 대신 `WebText`의 `asset_flags` 비트 0은 "글자가 레코드 뒤에 온다"는 뜻이다: 레코드에는 글자 자리가 비고 `text_len`이 뒤따르는 바이트 수이며, 그 바이트는 같은 `compose_rust_host_dispatch_event` 버퍼에서 레코드 바로 뒤에 놓인다. 버퍼 길이는 `u32` 인자이므로 레코드 한도에 묶이지 않는다. Host는 그 호출 안에서 둘을 함께 읽어 `EventPayload::WebText`의 글자로 넘기므로, 핸들러가 보는 값은 크기와 상관없이 같은 모양이다. 새 경계 함수는 없다(PR-2). 레코드 길이를 늘리지 않고 큰 바이트를 자산 경로의 방식대로 옮기기 위해서다(PR-4). 레코드 한도를 넘는 내용을 레코드에 바로 담을 수는 없다.
  - **이벤트 버퍼의 상한.** Renderer의 디스패치 버퍼는 64MiB까지 자란다. 레코드와 뒤따르는 내용을 합쳐 그보다 큰 이벤트는 보내지 않는다: 자원 요청이면 그 요청을 네트워크 오류로 끝내고, 페이지 메시지나 스크립트 결과이면 버리고 크기를 적은 `ProtocolError`를 한 번 보낸다. Host 쪽 핸들러는 잘린 값을 보지 않는다(fr92_an_event_over_the_buffer_ceiling_is_refused_cleanly).
  - **답이 없을 때.** `fail_resource`, 답 없이 버려진 응답자(Rust의 `Drop`이 같은 실패를 보낸다), 시간 초과는 모두 같은 결과, 네트워크 오류다. 시간 초과는 30초이고 Renderer가 잰다. 요청이 시작된 곳이 Renderer이고, Host는 그 시계를 볼 수 없기 때문이다. 시간 초과로 닫힌 요청에는 `WebResourceCancelled`가 온다.
  - 페이지가 버린 요청(이동, 닫힘)에는 `WebResourceCancelled`(요청 번호)가 오고, 그 뒤의 답은 오류 없이 버린다. 포크의 `WebResourceReply`가 어느 스레드에서든 한 번, 나중에 답하는 모양이라 이 흐름이 그대로 맞는다.
- **페이지 쪽 다리.** Renderer가 문서 시작 스크립트 하나로 `window.darkpyonix.postMessage(json)`(페이지에서 Host로, `WebMessage`)와 `window.darkpyonix.addEventListener('message', ...)`(Host에서 페이지로)를 정의한다. 이 다리는 앱의 출처(설정한 `url`의 출처, 앱 스킴, `allowed_origins`; 포크의 `WebViewOrigins`)에만 설치되고, 다른 출처나 프레임의 메시지는 버린다. `WebFocusLeaving`과 `WebTitleChanged`는 출처와 상관없이 어느 페이지에서나 온다. 웹 대상의 차이는 아래 "웹 대상"에 있다.
- **보안 기본값.** 주 프레임 이동은 모두 `WebNavigationStarting`을 거친다. 핸들러가 없으면 앱의 출처(위와 같음)만 허용한다. 새 창은 열리지 않고 `WebNewWindowRequested`로 알려질 뿐이다. `file://`은 `file_root`가 비어 있으면 막고, 있으면 그 폴더 아래만 허용한다. 개발자 도구는 꺼져 있다.
- **포커스, 키, IME.** 페이지 안의 글자 입력과 IME 조합은 웹뷰의 것이고, 장면의 IME 세션은 웹뷰가 포커스를 가진 동안 끝나 있다(C5는 Compose가 그리는 글자에 대한 조건이고, 웹 페이지의 글자는 그 페이지의 것이다). 페이지를 누르면 Compose 포커스가 이 노드로 오고 `NativeViewFocus(1)`이 온다. Tab으로 노드에 들어오면 페이지의 첫 요소(Shift+Tab이면 마지막)에 포커스가 가고, 페이지 끝에서 Tab이 나가면 `WebFocusLeaving`(방향) 뒤에 `NativeViewFocus(0)`이 오고 Compose 포커스가 다음(또는 앞) 노드로 간다. 앱의 단축키(Cmd/Ctrl+W, Q, 앱의 키맵)는 페이지보다 먼저 앱에 오며, FR-12의 `KeyDown`으로 와서 소비되지 않으면 페이지로 간다. iOS와 Android의 화면 키보드는 페이지의 입력 칸이 띄우고, Compose의 IME 세션과 섞이지 않는다.
- **Linux 창 루프.** WebKitGTK는 창의 스레드에서 GTK 메인 컨텍스트를 돌려야 한다. `WebView`가 하나라도 살아 있는 동안 Renderer의 X11 창 루프(Kotlin/Native와 GraalVM 둘 다)는 창의 X 연결과 함께 포크의 `pollDescriptors()`(GLib의 `g_main_context_query`가 준 서술자들)를 기다리고, 돌 때마다 `pump()`를 부른다. 만든 뒤의 `onReady`는 그 첫 `pump()`에서 온다. 살아 있는 `WebView`가 없으면 루프는 지금과 같고 GTK를 건드리지 않는다. Windows와 macOS에서는 두 호출이 아무 일도 하지 않으므로, 루프는 OS와 상관없이 같은 모양으로 부를 수 있다. 이 둘은 Renderer 안의 호출이고 경계 진입점이 아니다.
- **뷰의 핸들.** Windows의 자식 HWND, Apple의 `NSView`/`UIView`, Linux의 GtkPlug X 창은 포크의 `NativeViews.attach`로, Android의 `View`는 `AndroidView`로, 웹의 `<iframe>`은 FR-81의 Web 자리로 붙는다.
- **iOS.** `WKWebView`를 FR-81의 iOS 자리(`UIKitView`)에 붙인다. 앱 스킴은 `WKURLSchemeHandler`가 받는다. 웹 콘텐츠 프로세스가 끝나면(`webViewWebContentProcessDidTerminate`) `WebProcessGone`이다. `dev_tools`는 iOS 16.4 이상의 `isInspectable`이다. 앱 단축키는 하드웨어 키보드가 있을 때 `UIKeyCommand`로 먼저 앱에 온다.
- **Android.** `android.webkit.WebView`를 FR-81의 Android 자리(`AndroidView`)에 붙인다. Android의 WebView는 임의의 스킴으로 문서를 열 수 없다. 그래서 앱 스킴 `s`의 URL `s://host/path`는 페이지에서 `https://host.s.localhost/path`로 보이고(스킴마다 따로인 출처. `.localhost`는 네트워크로 해석되지 않는다. 스킴마다 출처가 달라서 허용 출처와 저장소가 스킴끼리 섞이지 않는다. fork #347의 `SchemeHosts`), `shouldInterceptRequest`가 받는다. 이벤트의 URL은 언제나 `s://host/path`의 모양이므로 Host 코드는 OS마다 같다. `shouldInterceptRequest`는 WebView의 스레드에서 불리므로, Renderer는 요청을 UI 스레드로 넘겨 이벤트로 보내고 그 스레드는 답을 기다린다(30초 규칙은 같다). 시스템 WebView 패키지가 없거나 꺼져 있으면 `WebViewUnavailable`, 렌더러 프로세스가 끝나면(`onRenderProcessGone`) `WebProcessGone`이다. `dev_tools`는 `setWebContentsDebuggingEnabled`이다. 시스템의 뒤로 가기는 FR-91의 규칙을 따르고, 페이지의 기록을 거슬러 가는 일은 앱이 `go_back`으로 한다.
- **웹 대상.** Renderer(Kotlin/Wasm)가 `<iframe>`을 만들어 FR-81의 Web 자리에 붙인다. 브라우저의 동일 출처 규칙 때문에 다른 출처의 문서에는 스크립트를 넣을 수도, 그 안의 일을 볼 수도 없다. 그래서 규칙은 문서의 출처에 따라 둘로 나뉜다.
  - **페이지와 같은 출처의 문서**(`html`은 `srcdoc`로, 앱 스킴, 같은 출처의 `url`): Renderer가 다리와 `document_start_scripts`를 문서의 첫 스크립트로 넣는다(`srcdoc`에는 앞에 붙이고, 앱 스킴 응답에는 서비스 워커가 앞에 붙인다). 이 문서에서는 데스크톱과 같이 `WebNavigationStarting`(Navigation API의 `navigate` 사건), `WebNewWindowRequested`(`window.open`과 `target=_blank`), `WebTitleChanged`, `evaluate_javascript`, 앱 단축키를 먼저 앱에 주는 일이 모두 된다.
  - **다른 출처의 문서.** `<iframe>`은 `sandbox="allow-scripts allow-same-origin allow-forms"`이므로 최상위 페이지를 옮기거나 새 창을 열 수 없다. 그 안의 이동은 미리 볼 수 없어 `WebNavigationStarting`이 오지 않고, `WebLoadFinished`만 `load` 사건에서 온다. 브라우저가 실패를 알리지 않으므로 성공 비트는 늘 1이다. `evaluate_javascript`는 `WebScriptResult`의 오류 `"cross-origin document"`로 끝난다. `allowed_origins`에 든 출처의 문서는 다리 없이 `window.parent.postMessage({ darkpyonix: json }, '*')`로 보내고 같은 모양의 `message` 사건으로 받는다. Renderer는 `event.source`가 그 `<iframe>`이고 `event.origin`이 앱의 출처일 때만 `WebMessage`로 넘긴다. 키는 포커스를 가진 문서의 것이므로, 이 문서가 포커스를 가진 동안 앱 단축키는 앱에 오지 않는다.
  - **앱 스킴.** 앱 스킴 `s`의 URL `s://host/path`는 페이지의 출처 아래 `/__compose_rust/s/<node-key>/host/path`로 보이고, Renderer가 등록한 서비스 워커가 받는다. `<node-key>`는 노드마다 Renderer가 정하는 무작위 열쇠다: 같은 스킴을 쓰는 `WebView`가 여럿이어도 요청이 그것을 만든 노드에만 가고, 페이지의 상대 요청도 열쇠를 지닌다. 같은 출처의 `url`도 `/__compose_rust/-/<node-key>/path`로 이 워커를 지나, 문서 시작 스크립트가 페이지 자신의 스크립트보다 먼저 돈다. 서비스 워커는 요청을 `MessageChannel`로 Renderer에 넘기고, Renderer는 그것을 `WebResourceRequested`로 보낸다. 이벤트의 URL은 `s://host/path` 모양이다. 이 길의 JS(서비스 워커와 그 메시지)는 페이지와 Renderer 사이의 일이고, Host와 Renderer 사이의 경계 호출 길에는 JS가 없다(PR-6). 서비스 워커를 쓸 수 없으면(HTTPS도 `localhost`도 아닌 페이지, 또는 브라우저가 막음) `schemes`가 비어 있지 않은 노드는 `WebViewUnavailable("service worker unavailable")`을 받고 대체 내용을 그린다.
  - **포커스.** Renderer는 `<iframe>` 앞뒤에 `tabindex=0`인 보이지 않는 경계 요소를 둔다. `<iframe>`이 포커스를 잃고 뒤 경계가 포커스를 받으면 `WebFocusLeaving(Forward)`, 앞 경계면 `Backward`이고, 그 뒤 포커스를 Compose 캔버스로 돌린다. 다른 출처의 문서에서도 같다.
  - **쓰지 않는 것.** `dev_tools`, `profile`, `user_agent_suffix`는 웹에서 아무 일도 하지 않는다. 브라우저의 개발자 도구와 저장소는 브라우저의 것이고, 사용자 에이전트는 페이지가 바꿀 수 없다. `file://`은 늘 막힌다. `WebProcessGone`은 오지 않는다(브라우저가 알리지 않는다). 서비스 워커 경우 밖의 `WebViewUnavailable`도 오지 않는다.
  - **웹의 한계.** 아래는 웹 대상에서만 생기는 한계이고, 각각 정해진 결과로 끝난다. 앱 코드는 이 결과를 보고 웹에서 다르게 할 수 있다.
    1. 다른 출처의 문서 안의 이동은 가로챌 수 없다. `WebNavigationStarting`이 오지 않고, 핸들러가 이동을 막을 수 없다.
    2. 다른 출처의 문서의 `WebLoadFinished`는 성공 비트가 늘 1이다. 브라우저가 실패를 알리지 않는다.
    3. 다른 출처의 문서에서 `evaluate_javascript`는 `WebScriptResult`의 오류 `"cross-origin document"`로 끝난다.
    4. 다른 출처의 문서에는 다리와 `document_start_scripts`가 들어가지 않는다. `allowed_origins`의 출처가 보낸 `{ darkpyonix: json }`만 `WebMessage`가 되고, 다른 출처의 메시지는 버린다. `post_message`는 그 문서에 닿지 않는다.
    5. 다른 출처의 문서는 `WebTitleChanged`를 보내지 않는다. 제목을 읽을 수 없다.
    6. 다른 출처의 문서는 새 창을 열 수 없고(`sandbox`), `WebNewWindowRequested`도 오지 않는다.
    7. 다른 출처의 문서가 포커스를 가진 동안 앱 단축키는 앱에 오지 않는다. 키는 그 문서의 것이다.
    8. `WebProcessGone`은 어느 문서에서도 오지 않는다.
    9. `dev_tools`, `profile`, `user_agent_suffix`는 아무 일도 하지 않는다. 바꿔도 뷰를 다시 만들지 않고 디버그 경고도 없다.
    10. `file://`은 `file_root`와 상관없이 늘 막힌다.
    11. 앱 스킴은 서비스 워커가 있어야 한다. 없으면 `WebViewUnavailable("service worker unavailable")`이고, 이것이 웹의 유일한 `WebViewUnavailable`이다.
- **수명.** 노드가 처음 구성될 때 만들고, 숨겨지면(FR-81의 숨김, 예를 들어 선택되지 않은 탭) 페이지와 상태를 그대로 둔다. 노드가 트리에서 빠지면 떼고 없앤다. 같은 `profile`을 쓰는 여러 `WebView`는 쿠키와 저장소를 나눈다.
- **dioxus-compose**는 이것을 `<webview>` 요소로 드러낸다. 그 행은 dioxus-compose의 SPEC이 정한다.

| 플랫폼 | 웹뷰 | 사용할 수 없을 때 |
|---|---|---|
| macOS | `WKWebView`(시스템 WebKit, 배포할 것 없음) | 없음(macOS에는 늘 있음) |
| Windows | WebView2 Evergreen 런타임 | 런타임이 없음: `WebViewUnavailable`과 대체 내용 |
| Linux(X11) | WebKitGTK 4.1, XEmbed | 라이브러리가 없음, 또는 XWayland 없는 Wayland: 같음 |
| Android | `android.webkit.WebView` | 시스템 WebView 패키지가 없거나 꺼짐: 같음 |
| iOS | `WKWebView` | 없음 |
| 웹 | `<iframe>`, FR-81의 Web 자리 | 서비스 워커가 없는데 `schemes`를 씀: 같음 |

#### 92.1 와이어

새 번호는 스키마 차례 6에 원장에 예약하고 추가 전용으로 붙인다. 스키마 해시가 바뀐다. 경계 진입점은 늘지 않는다(PR-2).

- **위젯 49 `WebView`.** `NativeView`와 달리 자식을 받는다. 자식은 대체 내용 슬롯이다.
- **속성.** 문자열 목록(239, 241, 242)은 `count: u32` 뒤에 항목마다 `len: u32`와 UTF-8이 오는 `Bytes`다. 리틀 엔디언, 4바이트 정렬이고, 새 필드 형식은 없다. 숨김은 FR-81의 190 `NativeVisible`, 포커스 핸들러는 191 `OnNativeViewFocus`를 그대로 쓴다.

| 태그 | 이름 | 형식 | 읽는 때 |
|---|---|---|---|
| 234 | `WebUrl` | String | 바뀌면 다시 불러옴 |
| 235 | `WebHtml` | String | 바뀌면 다시 불러옴 |
| 236 | `WebBaseUrl` | String | `WebHtml`과 함께 |
| 237 | `WebDevTools` | Bool | 만들 때(바뀌면 다시 만듦) |
| 238 | `WebProfile` | String(빈 값은 임시) | 만들 때 |
| 239 | `WebDocumentStartScripts` | Bytes(문자열 목록) | 만들 때 |
| 240 | `WebUserAgentSuffix` | String | 만들 때 |
| 241 | `WebSchemes` | Bytes(문자열 목록) | 만들 때 |
| 242 | `WebAllowedOrigins` | Bytes(문자열 목록) | 만들 때 |
| 243 | `WebFileRoot` | String(절대 폴더, 빈 값은 막음) | 만들 때 |
| 244~254 | `OnWebNavigationStarting`, `OnWebNewWindowRequested`, `OnWebLoadFinished`, `OnWebTitleChanged`, `OnWebMessage`, `OnWebResourceRequested`, `OnWebResourceCancelled`, `OnWebScriptResult`, `OnWebFocusLeaving`, `OnWebProcessGone`, `OnWebViewUnavailable` | 핸들러 | |

- **이벤트 페이로드 형식 둘.**
  - 49 `WebText`: 머리 16바이트, `request_id: u32@16`, `flags: u32@20`, `asset_flags: u16@24`, 예약 `u16@26`(0), `text_len: u32@28`, 32부터 UTF-8. 길이는 32 + 글자이고 4로 채운다. `asset_flags` 비트 0이 켜지면 레코드는 32바이트에서 끝나고, `text_len`바이트의 UTF-8 글자가 같은 디스패치 버퍼에서 레코드 바로 뒤에 온다(위 "본문 크기"). `flags`는 아래 표의 이벤트별 뜻을 그대로 갖는다. 큰 글자가 올 수 있는 것은 `WebMessage`와 `WebScriptResult`이지만 규칙은 모든 49 이벤트에 같다.
  - 50 `WebResourceRequest`: 머리 16바이트, `request_id: u32@16`, `method_len: u32@20`, `url_len: u32@24`, `headers_len: u32@28`, `body_len: u32@32`, `asset_flags: u16@36`, 예약 `u16@38`(0), 그 뒤 40부터 메서드, URL, 헤더(`name\0value\0` 쌍), 본문. 길이는 40 + 각 부분이고 4로 채운다. 네 부분을 합쳐 레코드 한도를 넘으면 `asset_flags` 비트 0을 켜고 레코드는 40바이트에서 끝나며, 네 부분이 같은 순서로 같은 디스패치 버퍼에서 레코드 바로 뒤에 온다(`WebText`와 같은 규칙). 큰 POST 본문을 앱 스킴으로 올리는 경우다.

| 이벤트 | 이름 | 페이로드 | `request_id` | `flags` | 글자 |
|---|---|---|---|---|---|
| 74 | `WebViewUnavailable` | 49 | 0 | 0 | 이유 |
| 75 | `WebNavigationStarting` | 49 | 0 | 비트 0 사용자가 시작 | URL |
| 76 | `WebNewWindowRequested` | 49 | 0 | 비트 0 사용자가 시작 | URL |
| 77 | `WebLoadFinished` | 49 | 0 | 비트 0 성공 | URL |
| 78 | `WebTitleChanged` | 49 | 0 | 0 | 제목 |
| 79 | `WebMessage` | 49 | 0 | 0 | JSON |
| 80 | `WebResourceRequested` | 50 | 번호 | | |
| 81 | `WebResourceCancelled` | 49 | 번호 | 0 | 빈 값 |
| 82 | `WebScriptResult` | 49 | 번호 | 비트 0 오류 | 결과 JSON 또는 오류 |
| 83 | `WebFocusLeaving` | 49 | 0 | `WebFocusDirection` | 빈 값 |
| 84 | `WebProcessGone` | 49 | 0 | 0 | 이유 |

`WebNavigationStarting`의 소비는 FR-12의 동기 반환값이고 새 칸이 없다.

- **명령.**

| 태그 | 이름 | 모양 |
|---|---|---|
| 44 | `WebViewAction` | 머리 4, `node_id: u32@4`, `op: u32@8`(`WebViewOp`), `value: f32@12`(확대 배율). 16바이트 고정 |
| 45 | `WebPostMessage` | 머리 4, `node_id: u32@4`, `flags: u16@8`, 예약 `u16@10`(0), `len: u32@12`, 16부터 UTF-8 JSON, 4로 채움. `flags` 비트 0이 켜지면 JSON 자리에 자산 id `u32` 하나가 오고 `len`은 4다 |
| 46 | `WebEvaluateJavascript` | 머리 4, `node_id: u32@4`, `request_id: u32@8`, `flags: u16@12`, 예약 `u16@14`(0), `len: u32@16`, 20부터 UTF-8 스크립트, 4로 채움. `flags` 비트 0이 켜지면 스크립트 자리에 자산 id `u32` 하나가 오고 `len`은 4다 |
| 47 | `WebAnswerResource` | 머리 4, `node_id: u32@4`, `request_id: u32@8`, `status: u16@12`, `flags: u16@14`, `mime_len: u32@16`, `headers_len: u32@20`, `body_len: u32@24`, 28부터 MIME, 헤더(`name\0value\0` 쌍), 본문, 4로 채움. `flags` 비트 0이 켜지면 본문 자리에 자산 id `u32` 하나가 오고 `body_len`은 4다. `flags` 비트 1이 켜지면 MIME과 헤더 자리에 자산 id `u32` 하나가 오고 `mime_len`은 0, `headers_len`은 4이며, 그 `Bytes` 자산은 `mime\0` 뒤에 헤더 쌍이 오는 같은 모양이다. 두 비트는 함께 켤 수 있다. `body_len`은 레코드 한도(65,532바이트) 안이다 |
| 48 | `WebFailResource` | 머리 4, `node_id: u32@4`, `request_id: u32@8`, `reserved: u32@12`(0). 16바이트 고정 |

- **열거형.** `WebViewOp`(u32): 0 `Reload`, 1 `Stop`, 2 `GoBack`, 3 `GoForward`, 4 `SetZoom`. `WebFocusDirection`(u32): 0 `Forward`(Tab), 1 `Backward`(Shift+Tab).
- **오류(NFR-7).** 새 코드 `TableError.INVALID_WEB_COMMAND`(27): 명령 44~48이 `WebView`가 아닌 노드를 향함, 모르는 `WebViewOp`, 맞지 않는 길이, 없는 자산 id. 그 레코드만 버리고 `ProtocolError`로 보고하며 프로세스는 죽지 않는다. 페이지가 이미 버린 요청 번호에 온 답은 오류가 아니고 조용히 버린다. `WebView`가 아닌 노드의 `Web*` 속성은 기존 `UNSUPPORTED_PROPERTY`다.
- **Host API.** `ui::WebView`(위 속성과 `on_*` 핸들러, 자식은 대체 내용), `WebViewHandle`(`use_web_view_handle()`), `WebResourceResponder`(`Send`; `answer`, `fail`, `Drop`은 `fail`), 이벤트 `EventPayload::WebText`와 `EventPayload::WebResourceRequest`, 열거형 `WebViewOp`, `WebFocusDirection`. 이 Rust 작성 API는 모두 기능 `webview` 뒤에 있다. 와이어의 열거형과 레코드는 기능과 상관없이 늘 있다.

#### 92.2 수용 기준

시험 이름은 아래와 같다. 플랫폼 시험은 그 OS의 CI 러너(iOS는 시뮬레이터, Android는 에뮬레이터, 웹은 헤드리스 Chromium)에서 돈다.

1. 새 위젯과 속성, 이벤트, 명령이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩되며, 체크인된 프로토콜 벡터에 덧붙고 기존 레코드는 그대로다(fr92_web_view_records_round_trip_through_the_protocol_vectors).
2. `webview` 기능을 켜지 않은 앱의 실행 파일에는 웹뷰 기호와 라이브러리 참조가 없고, 기능을 켰지만 `WebView`를 띄우지 않은 앱은 웹뷰 라이브러리를 불러오지 않는다. 각 데스크톱 OS에서 두 앱을 띄워, 불러온 라이브러리 목록에 WebKit/WebView2/WebKitGTK가 없는 것을 확인한다(NFR-2, fr92_web_view_feature_off_links_no_web_view, fr92_web_view_library_loads_on_first_node). macOS에서는 목록을 대조 프로세스와 비교한다([leader, 2026-12-14]). macOS 26에서는 `[NSApplication finishLaunching]`이 모든 AppKit 프로세스에 WebKit을 불러온다. 렌더러도 미디어 프레임워크도 없는 빈 AppKit 창으로 macOS 26.5.1에서 확인했고(2026-12-14), CI의 macos-26 이미지에서도 기능을 끈 앱에 WebKit이 올라와 있었다. 그래서 목록에 WebKit이 없다는 확인은 macOS에서 어떤 앱에도 성립하지 않는다. 대조 프로세스는 같은 실행 파일을 렌더러를 띄우지 않고 빈 AppKit 창만 열어 실행한 것이다. 앱은 첫 `WebView` 노드 전에, 대조 프로세스가 불러오지 않은 웹뷰 라이브러리를 불러오지 않아야 한다. 대조 프로세스가 이미 웹뷰 라이브러리를 불러온 경우, 첫 노드 뒤의 증거는 페이지 로드 완료 이벤트다. Linux와 Windows는 목록에 없는 것을 그대로 확인한다.
3. `data:` 페이지를 불러오면 `WebLoadFinished`가 성공으로 한 번 온다(fr92_data_page_reports_load_finished).
4. `evaluate_javascript("1+1")`의 결과가 `WebScriptResult`로 `2`다(fr92_evaluate_javascript_returns_the_result).
5. 다리 왕복: 페이지의 `window.darkpyonix.postMessage`가 `WebMessage`로 오고, `post_message`가 페이지의 `message` 사건으로 간다. 다른 출처의 iframe이 보낸 메시지는 오지 않는다(fr92_bridge_round_trips_and_drops_foreign_origins).
6. `app://` 요청이 `WebResourceRequested`로 오고, 워커 스레드에서 보낸 `answer_resource`의 바이트가 다음 프레임의 배치로 가서 페이지에 보인다. `fail_resource`, 답 없이 버려진 응답자, 30초 시간 초과는 모두 페이지의 `fetch`를 네트워크 오류로 끝내고, 시간 초과에는 `WebResourceCancelled`가 온다(fr92_app_scheme_answer_from_a_worker_reaches_the_page, fr92_unanswered_requests_end_as_network_errors). 시간 초과 시험은 Renderer의 시계를 바꿔 끼워 30초를 기다리지 않는다.
7. 레코드 한도(65,532바이트)를 넘는 본문의 답은 `AssetKind` 7 `Bytes` 자산으로 가고 페이지가 같은 바이트를 그대로 받는다. 한도를 넘는 `post_message` 메시지, 실행할 스크립트, 페이지에서 오는 메시지와 앱 스킴으로 가는 큰 요청 본문도 같은 길로 가서 그대로 닿는다(fr92_large_answer_headers_go_by_asset, fr92_a_large_scheme_request_body_reaches_the_host, fr92_a_body_over_the_record_limit_goes_by_asset, fr92_a_post_message_over_the_record_limit_goes_by_asset, fr92_a_script_over_the_record_limit_goes_by_asset, fr92_a_page_message_over_the_record_limit_arrives_whole). 한도 안의 내용은 비트 0이 꺼진 채 레코드에 바로 담긴다.
8. 핸들러가 소비한 `WebNavigationStarting`은 이동을 막고, 핸들러가 없으면 앱의 출처 밖으로의 이동이 막힌다. 새 창 요청은 창을 열지 않고 `WebNewWindowRequested` 하나가 된다. `file_root`가 비면 `file://`이 막히고, 폴더를 주면 그 아래만 열린다(fr92_navigation_policy_and_file_root).
9. 만들 때 읽는 속성을 바꾸면 뷰가 다시 만들어지고, Host의 디버그 경고가 그 노드에 한 번만 나온다(fr92_create_only_change_recreates_and_warns_once).
10. 릴리스 프로필의 Host는 `dev_tools=true`를 받아도 거짓을 보낸다(fr92_release_profile_sends_dev_tools_off).
11. 배치: 스크롤 컨테이너에 잘리고 메뉴 구멍이 난 `WebView`의 화면 캡처가 FR-81의 기준과 같은 결과다. Windows에서는 DPI가 바뀐 뒤에도 같다(fr92_web_view_is_clipped_and_holed_like_a_native_view).
12. 포커스: 누름과 Tab으로 들어가 `NativeViewFocus(1)`이 오고, Tab으로 나오면 `WebFocusLeaving(Forward)` 뒤에 `NativeViewFocus(0)`이 온다. 페이지가 포커스를 가진 동안 앱 단축키가 `KeyDown`으로 앱에 먼저 온다(fr92_focus_enters_and_leaves_the_page, fr92_app_shortcuts_reach_the_app_first).
13. 사용할 수 없음: Windows에서 런타임 경로를 숨기고, Linux에서 라이브러리 없이 띄우고, XWayland 없는 Wayland에서 띄우면 `WebViewUnavailable`이 이유 문자열과 함께 노드마다 한 번 오고 대체 내용이 그려지며, 아무것도 죽지 않는다(NFR-7, fr92_unavailable_web_view_draws_the_fallback).
14. 웹 콘텐츠 프로세스를 죽이면 `WebProcessGone`이 오고 대체 내용이 그려진다(fr92_process_gone_draws_the_fallback).
15. Linux: `WebView`가 살아 있는 동안 창이 아무 입력 없이도 페이지의 타이머(`setInterval`)를 제때 돌리고, 마지막 `WebView`가 없어진 뒤에는 루프가 GTK 서술자를 기다리지 않는다(fr92_linux_loop_pumps_gtk_only_while_a_web_view_lives).
16. `WebView`가 아닌 노드를 향한 명령 44~48과 모르는 `WebViewOp`는 `INVALID_WEB_COMMAND`로 보고되고, 같은 배치의 나머지는 적용된다(fr92_web_command_errors_are_protocol_errors).
17. iOS(시뮬레이터): 기준 3, 4, 5, 6, 8이 `WKWebView`에서 같은 결과이고, `WKURLSchemeHandler`가 앱 스킴을 받으며, 웹 콘텐츠 프로세스를 끝내면 `WebProcessGone`이 온다(fr92_ios_web_view_runs_the_shared_cases, fr92_ios_process_gone_draws_the_fallback).
18. Android(에뮬레이터): 기준 3, 4, 5, 6, 8이 `android.webkit.WebView`에서 같은 결과다. 페이지는 `https://<host>.app.localhost/...`에서 오지만 `WebResourceRequested`의 URL은 `app://...`이다. `onRenderProcessGone`은 `WebProcessGone`이 되고, 시스템 WebView를 끈 에뮬레이터에서는 `WebViewUnavailable`이다(fr92_android_web_view_runs_the_shared_cases, fr92_android_scheme_url_is_reported_canonically, fr92_android_unavailable_and_process_gone).
19. 웹(헤드리스 Chromium): `<iframe>`이 FR-81의 Web 자리에서 노드의 사각형을 따라 같은 프레임에 움직이고, 조상의 자르기와 구멍(`clip-path`)을 따른다. 같은 출처의 `srcdoc` 문서에서 기준 3, 4, 5가 같은 결과다. 다른 출처의 문서에서는 `evaluate_javascript`가 `"cross-origin document"` 오류이고, `allowed_origins`의 출처가 보낸 `{ darkpyonix: json }`만 `WebMessage`가 된다. 서비스 워커가 답한 `app://` 요청의 바이트가 페이지에 보인다. 앞뒤 경계 요소로 Tab이 나가면 `WebFocusLeaving`이 방향과 함께 온다(fr92_web_iframe_follows_the_web_slot, fr92_web_same_origin_document_runs_the_shared_cases, fr92_web_cross_origin_document_rules, fr92_web_app_scheme_through_the_service_worker, fr92_web_focus_leaves_through_the_sentinels).
20. 웹: 서비스 워커를 쓸 수 없는 페이지에서 `schemes`를 준 노드는 `WebViewUnavailable("service worker unavailable")`을 받고 대체 내용을 그린다(fr92_web_without_service_worker_is_unavailable).
21. 웹의 한계(헤드리스 Chromium): 위 "웹의 한계"의 각 줄이 적힌 결과로 끝나고, 아무것도 죽지 않는다.
   1. 다른 출처의 문서 안에서 링크를 누르면 이동은 일어나고 `WebNavigationStarting`은 오지 않으며, 소비하는 핸들러가 있어도 막히지 않는다(fr92_web_cross_origin_navigation_is_not_intercepted).
   2. 없는 경로를 가리키는 다른 출처의 문서도 `WebLoadFinished`의 성공 비트가 1이다(fr92_web_cross_origin_load_always_reports_success).
   3. 다른 출처의 문서에 `evaluate_javascript`를 보내면 `WebScriptResult`가 오류 `"cross-origin document"`로 온다(fr92_web_cross_origin_evaluate_javascript_fails).
   4. 다른 출처의 문서에는 `window.darkpyonix`와 `document_start_scripts`가 없고, `allowed_origins` 밖의 출처가 보낸 `{ darkpyonix: json }`은 `WebMessage`가 되지 않으며, `post_message`는 그 문서의 `message` 사건이 되지 않는다(fr92_web_cross_origin_gets_no_bridge_or_scripts).
   5. 다른 출처의 문서가 `document.title`을 바꿔도 `WebTitleChanged`가 오지 않는다(fr92_web_cross_origin_title_is_not_reported).
   6. 다른 출처의 문서의 `window.open`은 창을 열지 않고 `WebNewWindowRequested`도 오지 않는다(fr92_web_cross_origin_new_window_is_blocked_silently).
   7. 다른 출처의 문서가 포커스를 가진 동안 앱 단축키를 누르면 `KeyDown`이 앱에 오지 않는다(fr92_web_cross_origin_focus_keeps_app_shortcuts).
   8. `<iframe>`의 문서가 무한 루프로 멈추거나 브라우저가 프레임을 버려도 `WebProcessGone`이 오지 않는다(fr92_web_never_reports_process_gone).
   9. `dev_tools`, `profile`, `user_agent_suffix`를 바꿔도 `<iframe>`이 다시 만들어지지 않고(페이지 상태가 남음) 디버그 경고가 없다(fr92_web_ignores_dev_tools_profile_and_user_agent).
   10. `file_root`를 준 노드에서도 `file://` 이동과 `fetch`가 막힌다(fr92_web_blocks_file_urls_regardless_of_file_root).
   11. 서비스 워커가 있는 페이지에서는 어떤 설정으로도 `WebViewUnavailable`이 오지 않는다(fr92_web_reports_unavailable_only_without_service_worker). 서비스 워커가 없는 경우는 기준 20이다.
22. 기능을 켰을 때 늘어나는 실행 파일 크기를 데스크톱 OS마다 재어 이 항목에 적는다(fr92_web_view_feature_size_is_recorded).
23. 손 확인(§6, §7과 같이 자동화할 수 없음): 페이지 안의 한국어 IME 입력(macOS, Windows, iOS와 Android의 화면 키보드, 웹의 Chromium과 Safari), 그리고 VoiceOver(macOS, iOS), Narrator, TalkBack이 페이지 내용을 읽는 것. 소유자 확인 항목이다(darkpyonix#141).

#### 92.3 Android: 별도 Activity와 프로세스의 웹뷰 화면 (`Agreed`, 이슈 #1180, 요청: Ember #80, Ember FR-W5i, [leader, 2026-12-11])

요청한 쪽: Ember #80(휴대폰 IDE 창, Ember FR-W5i). 휴대폰의 IDE 창은 툴킷의 `WebView` 위젯이지만, 런처
프로세스는 웹뷰를 한 번도 만들지 않아야 한다. 웹뷰 프로세스의 메모리와 충돌이 런처를 끌고 가지 않게 하기
위해서다. 툴킷 자신의 UI는 그대로 Compose이고(INTENT §2), 이 화면은 앱이 고른 웹 콘텐츠다.

- **API(기능 `webview`, Android만).** `compose_rust::android::open_web_screen(WebScreen) -> Result<WebScreenHandle, WebScreenError>`.
  `WebScreen`은 `url`(필수), `allowed_origins`(기본: `url`의 출처 하나), `loopback_only: bool`(기본 true),
  `title`(최근 앱 목록에 보이는 이름)을 갖는다. 핸들은 `close()`와 `on_closed(FnMut(WebScreenClosed))`를 갖고,
  `WebScreenClosed`는 `Back`(사용자가 뒤로 가기로 닫음), `Closed`(앱이 `close()`), `ProcessGone`(웹뷰 프로세스가
  죽음)이다. 한 번에 하나의 화면만 열린다. 이미 열려 있으면 그 화면을 앞으로 가져오고 같은 핸들을 돌려준다.
- **Activity와 프로세스.** 크레이트가 싣는 Android Kotlin이 `WebScreenActivity`를 두고, 앱 매니페스트에
  `android:process=":web"`으로 선언된다(dx 템플릿의 매니페스트 병합). Activity는 그 프로세스에서
  `android.webkit.WebView`를 만들고, `WebView.setDataDirectorySuffix("web")`를 첫 웹뷰 전에 부른다.
  런처 프로세스에서는 `WebView` 클래스, `WebViewFactory`, 웹뷰 패키지가 한 번도 불러지지 않는다.
- **출처 제한.** `loopback_only`가 true이면 `url`과 모든 이동은 `http(s)://127.0.0.1`, `[::1]`,
  `localhost`의 출처만 허용한다. 허용 밖으로의 이동과 새 창 요청은 막고, 막은 것은 `WebScreenError`가 아니라
  로그 한 줄로 남긴다. `loopback_only`가 true인데 `url`이 루프백이 아니면 열지 않고
  `WebScreenError::OriginNotAllowed`를 돌려준다.
- **막은 링크를 앱에 알림 ([leader], 2027-01-02, 요청: Ember #1701).** 핸들의 `on_blocked(FnMut(&WebScreenBlocked))`는
  페이지가 허용 밖으로 이동하려다 막힐 때(링크, 스크립트, 리다이렉트)와 새 창을 청할 때마다 불린다. 앱은 이것으로 링크를
  시스템 브라우저에서 열 수 있다. 툴킷은 스스로 아무것도 열지 않는다.
  - `WebScreenBlocked`는 `url`(주소 전체), `new_window`(새 창 요청인지), `by_user`(사용자가 누른 것인지)를 갖는다.
    새 창은 어느 출처든 열리지 않으므로 허용한 출처의 새 창 요청도 알린다.
  - 주소는 페이지가 정한 값이라 믿을 수 없다. 스크립트도 이동을 시킬 수 있으므로, 앱이 열기 전에 `by_user`와 주소를
    확인해야 한다는 것을 API 문서에 적는다.
  - 프레임 안의 이동과 폼의 전송은 막기만 하고 알리지 않는다. 프레임은 사용자가 보던 페이지의 이동이 아니고, 폼은 주소만으로
    다시 보낼 수 없다.
  - 핸들러는 닫힘 신호처럼 다음 프레임에, 앱이 웹 화면 뒤에 가려 있어도 불린다. 한 프레임 전에 16개까지만 쌓고, 길이가
    65,536자를 넘는 주소는 알리지 않는다. 페이지가 앱을 알림으로 덮지 못하게 하기 위해서다. 넘친 것은 로그에만 남는다.
- **경계.** 런처와 `:web` 프로세스 사이는 Android의 바인더 하나(`Messenger`)로 열기, 닫기, 닫힘 신호와 막은 링크의 알림만 오간다.
  페이지와 앱의 데이터는 이 길로 오가지 않는다. 데이터는 앱이 루프백에 연 서버로 간다(Ember의 설계).
  새 `compose_rust_host_*`/`compose_rust_renderer_*` 함수는 없다. 여는 요청은 Host의 Android 연결층이
  JNI 없이 크레이트의 Kotlin을 부르는 기존 길(FR-7 생성 심)로 간다. 생성 심에 항목을 더해야 하면 그 항목이
  이 요구의 일부다.
- **런처를 얼리지 않음 ([leader 승인], 2027-01-02).** 웹 화면은 떠 있는 동안 런처 프로세스의 서비스에 묶여 런처가
  얼지 않게 한다. Android는 화면에 보이지 않는 프로세스를 10초쯤 뒤에 얼리고, 페이지를 주는 서버가 그 안에 있다.
  이 연결로는 아무것도 오가지 않는다. 대신 웹 화면이 보이는 동안 런처가 계속 돌아 배터리를 더 쓴다. 화면이 닫히면
  연결도 끊는다.
- **뒤로 가기.** 웹뷰가 뒤로 갈 기록이 있으면 페이지 안에서 뒤로 가고, 없으면 Activity를 끝내고 `Back`을 보낸다.
- **수명.** 런처 Activity가 끝나면 웹 화면도 끝나고 `Closed`가 온다. `:web` 프로세스가 죽으면(`onRenderProcessGone`
  이나 프로세스 종료) 런처는 `ProcessGone`을 받고, 런처는 영향을 받지 않는다.
  이미 닫혔거나 프로세스가 죽은 화면의 `close()`는 조용히 무시하고, 닫힘 신호는 화면마다 한 번만 온다
  ([leader 승인] (darkpyonix leader, 2026-12-26, #1180)).
- **iOS.** 같은 API의 iOS 쪽은 별도 이슈로 뒤따른다(iOS는 별도 프로세스를 앱이 만들 수 없으므로 같은 프로세스의
  모달 화면이 된다). 이 절은 Android만 정한다.


수용 기준(Android 에뮬레이터):

1. `open_web_screen`으로 `http://127.0.0.1:<port>/`를 열면 `:web` 프로세스의 Activity에 페이지가 그려지고,
   `adb shell ps`에 `<package>:web` 프로세스가 보인다(fr92_android_web_screen_opens_in_its_own_process).
2. 런처 프로세스의 `/proc/self/maps`에 웹뷰 패키지의 라이브러리(`libwebviewchromium.so`)가 열기 전에도, 연 뒤에도,
   닫은 뒤에도 없다(fr92_android_launcher_process_never_loads_the_webview).
3. 루프백이 아닌 `url`은 `OriginNotAllowed`로 거절되고 Activity가 뜨지 않는다. 열린 페이지가 루프백 밖으로
   이동하려 하면 막히고 페이지가 그대로다(fr92_android_web_screen_is_loopback_only).
4. 기록이 없을 때 뒤로 가기는 화면을 닫고 `on_closed(Back)`이 한 번 온다. `close()`는 `Closed`를 한 번 보낸다
   (fr92_android_web_screen_reports_back_and_close).
5. `:web` 프로세스를 `kill`하면 `ProcessGone`이 오고 런처 화면은 계속 입력을 받는다
   (fr92_android_web_process_death_leaves_the_launcher_running).
6. 이미 열린 상태에서 다시 열면 새 Activity를 만들지 않고 같은 핸들을 돌려준다
   (fr92_android_second_open_reuses_the_screen).
7. 기능 `webview`를 끈 빌드에는 `open_web_screen`이 없고, 매니페스트에 `WebScreenActivity`가 병합되지 않는다
   (fr92_android_web_screen_absent_without_the_feature).
8. `:web` 프로세스가 죽은 화면과 이미 닫힌 화면의 `close()`는 아무것도 하지 않고, `on_closed`는 한 번만 불린다
   (fr92_closing_a_web_screen_that_ended_does_nothing).
9. 웹 화면이 런처를 덮은 채 15초가 지나도 런처 프로세스가 2초 넘게 멈추지 않고 페이지가 서버의 답을 받는다
   (fr92_android_the_application_runs_on_behind_a_web_screen).
10. 페이지가 허용 밖으로 이동하려다 막히면 그 주소가 한 번 알려지고, `target="_blank"` 링크를 누르면 창이 열리지 않은 채
    `new_window`와 `by_user`가 true로 알려진다. 프레임과 폼이 막힌 것은 알려지지 않는다(fr92_android_a_blocked_link_is_reported).
11. 핸들러는 다음 프레임에 차례대로 불리고, 핸들러 안에서 화면을 닫을 수 있으며, 닫힘보다 먼저 온 알림은 닫힘 신호보다
    먼저 전해진다. 쌓이는 알림은 16개를 넘지 않는다(fr92_a_web_screen_reports_what_it_blocked).


### FR-91 앱 수준의 뒤로 가기: `BackRequested` (`Agreed`, 이슈 #302, [leader, 2026-11-22])

휴대폰 폭에서 목록과 상세를 오가는 화면은 앱이 자기 탐색 스택을 갖고, 시스템의 뒤로 가기가 그 스택을 꺼내야 합니다. 지금은 열린 오버레이만 Esc와 Android Back으로 닫히고(21.3.2), 열린 오버레이가 없을 때의 뒤로 가기는 앱에 닿지 않습니다. 앱이 그것을 들을 방법이 없습니다.

- **사건 하나, 출처 넷.** 새 이벤트 `BackRequested`는 다음 넷 가운데 하나가 일어났고 열린 오버레이가 그것을 가져가지 않았을 때 옵니다.
  - Android의 시스템 뒤로 가기(제스처와 버튼). 21.3.2가 열린 오버레이에 먼저 줍니다.
  - Esc. 포커스된 컨트롤이 쓰지 않고(IME 조합 취소, 편집기의 제안 닫기 등, 21.3.2의 "안쪽 컨트롤이 먼저") 열린 오버레이도 없을 때입니다. `KeyDown` 핸들러가 Esc를 소비하면(FR-12) 오지 않습니다.
  - 마우스의 뒤로 버튼(버튼 4). 데스크톱과 웹입니다.
  - iOS의 왼쪽 가장자리 밀기. Compose의 플랫폼 `BackHandler`가 받는 것과 같은 제스처입니다.
- **받는 쪽은 노드입니다.** 핸들러 속성 `OnBackRequested`를 레이아웃 컨테이너와 `Window`가 받습니다. 사건은 그 창에서 이 속성을 가진 노드 가운데 **가장 안쪽**(트리 순서에서 가장 깊고, 같은 깊이면 나중의 것)에 먼저 가고, 소비되지 않으면 바깥 조상으로 올라갑니다. 화면이 바뀌어 상세 화면의 노드가 사라지면 그 핸들러도 자동으로 빠집니다. Compose의 `BackHandler`가 가장 나중에 구성된 것을 먼저 부르는 것과 같은 모델이고, 앱이 등록 순서를 손으로 맞출 일이 없습니다.
- **처리했는지는 동기 반환값입니다(FR-12).** 핸들러가 소비 표시를 남기면 처리한 것이고 사건은 거기서 끝납니다. 아무 핸들러도 소비하지 않으면 Renderer가 플랫폼의 기본 동작을 합니다. Android는 그 콜백을 잠시 끄고 다시 보내 시스템이 처리하게 합니다(첫 창이면 앱을 뒤로 보내고, 첫 창이 아니면 FR-53의 `WindowCloseRequested`). 데스크톱의 Esc와 버튼 4, iOS의 밀기에는 기본 동작이 없으므로 아무 일도 일어나지 않습니다. 웹의 버튼 4는 소비되지 않으면 브라우저의 뒤로 가기입니다.
- **켜고 끄는 값은 없습니다.** 핸들러가 있으면 켜진 것입니다. 끄려면 앱이 속성을 보내지 않습니다. Android에서 시스템이 예측 뒤로 가기 애니메이션을 미리 보이려면 "이 뒤로 가기를 앱이 가져가는가"를 사건 전에 알아야 하므로, Renderer는 그 창에 `OnBackRequested`를 가진 노드가 하나라도 있는 동안 콜백을 켜 둡니다. 예측 애니메이션 자체(진행도 전달)는 이 항목에 없고, 뒤로 가기가 끝났을 때 사건 하나만 옵니다.
- **와이어**: 이벤트 `BackRequested`(이벤트 태그 70), 페이로드 형식 `Back`(45) `source: u32`(`SystemBack = 1`, `Escape = 2`, `PointerBack = 3`, `EdgeSwipe = 4`, 모르는 값은 `ProtocolError`), 20바이트. 핸들러 속성 `OnBackRequested`(속성 태그 223). 경계 진입점은 늘지 않습니다. 스키마 해시가 움직입니다.
- **Rust API**: 레이아웃 컨테이너와 `Window!`의 `on_back_requested` 매개변수. 핸들러가 받는 `BackRequested`는 `source()`와 `consume()`을 가집니다. dioxus-compose의 `use_back_handler`와 탐색 스택은 그쪽 일입니다.

수용 기준:

1. `BackRequested`와 `OnBackRequested`가 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩되며(체크인된 프로토콜 벡터에 덧붙고 기존 레코드는 그대로), 모르는 `source`는 `ProtocolError`입니다(`fr91_back_requested_round_trips`).
2. 바깥 `Column`과 그 안의 `Box`가 모두 `OnBackRequested`를 가질 때, Esc는 `Box`에만 가고, `Box`가 소비하지 않으면 `Column`에 갑니다. 둘 다 소비하지 않으면 사건은 끝납니다(`fr91_back_goes_to_the_innermost_handler_first`).
3. 열린 `Sheet`가 있으면 Esc와 Android Back은 21.3.2대로 시트의 `OnDismiss`만 보내고 `BackRequested`는 오지 않습니다(`fr91_an_open_overlay_takes_back_first`).
4. 포커스된 `TextField`가 IME 조합 중이면 Esc는 조합을 취소하고 `BackRequested`는 오지 않습니다. `KeyDown`에서 Esc를 소비한 노드가 있어도 오지 않습니다(`fr91_escape_used_by_a_control_is_not_back`).
5. 마우스 버튼 4가 `PointerBack` 출처로 옵니다(데스크톱 렌더러 테스트, `fr91_pointer_back_button_is_back`).
6. Android: 소비된 Back은 Activity를 끝내지 않고, 소비되지 않은 Back은 시스템 기본 동작으로 갑니다(Android 계측 테스트 또는 Robolectric, `fr91_android_unhandled_back_falls_through`). `OnBackRequested`가 없는 창에서는 콜백이 꺼져 있습니다.
7. iOS의 가장자리 밀기가 `EdgeSwipe`로 오는 것은 시뮬레이터에서 손으로 확인하고 이 항목에 적습니다.
8. 핸들러를 가진 노드가 지워지면 다음 뒤로 가기는 그 노드에 가지 않습니다(`fr91_a_removed_handler_no_longer_hears_back`).

### FR-90 compose-rust API가 `rsx!`와 같은 표현력을 가집니다 (`Draft`, 1.0 뒤, 이슈 #933, #23)

> **출처([leader, 2026-11-21]).** FR-39의 수용 기준 39.4.7을 그대로 옮긴 항목입니다. 소유자는 이 기준의 확인을 1.0 뒤로 미뤘습니다(2026-11-20, INTENT D2의 "1.0 전의 세 결정" (3), 소유자의 선택은 "1.0 이후로 미루기"). 그래서 이 항목은 1.0의 조건이 아니고, FR-39의 상태는 이 기준 없이 39.4.8의 측정으로 정해집니다(FR-39 머리의 현황). 1.0의 릴리스 노트가 이 기준이 확인되지 않았다는 것을 적습니다.
>
> **현황(2026-11-21).** 확인되지 않았습니다. `compose-rust/benches/fr39/parity.sh`가 compose-rust API로 옮긴 샘플 열한 개의 Renderer 쪽 노드 트리를 고정된 `rsx!` 원본(dioxus-compose `dd1af76b`, `scripts/bench/fr39-baseline.env`)과 비교합니다. 이 비교는 기록된 실행이 없고 CI에서 돌지 않습니다. 원본은 2026년 10월의 샘플이라, 그 뒤에 다시 쓴 compose-rust 샘플과는 다를 수 있습니다.

1. **`rsx!`와 같은 표현력.** 오늘 `rsx!`로 말할 수 있는 것을 compose-rust API로 전부 말할 수 있습니다. FR-15의 위젯 전부와 그 속성, FR-10의 Modifier, FR-13의 프리미티브, 이벤트와 그 소비(FR-3, FR-12), 비제어 `TextField`와 `SetText`(FR-5), 윈도잉(FR-8), 스트리밍(FR-9), 디자인 시스템과 테마(FR-14), 에셋(FR-16), 커스텀 드로잉(FR-17), 창 설정(FR-19.3), 창 크기 클래스(FR-20), 탐색과 시트와 일시 메시지(FR-21), 워커 스레드의 갱신(PR-3)입니다. 저장소의 샘플을 compose-rust API로 옮긴 것과 지금의 `rsx!` 판이 같은 상호작용 뒤에 Renderer 쪽에서 같은 노드 트리를 만드는 것으로 확인합니다.
   - 소유자 결정(2026-11-20): 이 기준의 확인은 1.0 뒤로 미룹니다. 1.0의 릴리스 노트가 이 기준이 확인되지 않았다는 것을 적습니다.

### FR-40 HTML 텍스트 속성 (`Agreed`, 진행 중, 이슈 #106)

> **현황(2026-10-25).** develop에 있습니다. PR-2.1과 함께 PR #110(`feat/measure-call`)으로 병합되었습니다. 그 경로에서 나온 후속 문제는 #90, #91입니다. 속성 태그는 FR-40의 텍스트 속성이 110-116(`Font`=110, `WordBreak`=111, `OverflowWrap`=112, `TabSize`=113, `AbsoluteSize`=114, `SoftWrap`=115, `SpanFonts`=116)을 쓰고, 100-109는 `CodeEditor`(FR-38)가 가집니다. `SpanMetrics`는 속성 태그 218, `MeasureText` 요청 레코드는 96바이트(`span_metrics_offset@88`, `span_metrics_count@92`)를 씁니다(이슈 #930). `LineHeightEm`은 속성 태그 231이고, 그 칸을 더해 `MeasureText` 요청 레코드는 100바이트(`line_height_em@96`)입니다(이슈 #1139).

CSS가 크기와 글꼴을 정하는 텍스트(HTML 경로)를 그리고 재는 데 필요한 속성입니다. 측정 호출(PR-2.1)의 값이 그려진 값과 같으려면, 그리기도 같은 칸을 같은 뜻으로 받아야 합니다. 노드 단위 글꼴은 역할이 없는 텍스트에만 엽니다(INTENT D20, 2026-10-03 소유자 결정).

`Text`의 기본 모양과 FR-26 스팬 레코드에 다음을 더합니다. 측정 호출(PR-2.1)의 `MeasureText` 요청은 같은 칸을 같은 뜻으로 싣습니다. **측정과 그리기는 같은 해석 함수를 씁니다.**

1. `TypeRole::None`(태그 0). 타입 스케일을 쓰지 않고, 크기, 굵기, 행간, 자간, 글꼴을 명시적 값에서만 가져옵니다. 명시적 값이 없는 칸은 Renderer의 기본값(14dp, 400, normal)입니다.
2. `font: FontRef`. `TypeRole::None`일 때만 씁니다. 다음 셋 중 하나이고, 앞에서부터 처음 해석되는 것을 씁니다(CSS 글꼴 목록).
   - `Asset(id)`: FR-16 에셋. FR-23.2의 `AssetKind::Font`를 그대로 씁니다. 앱이 바이트를 제공하고(`@font-face src`), 크레이트가 받아오지 않습니다.
   - `System(name)`: 시스템 패밀리 이름. 이름 문자열은 레코드 뒤 페이로드에 놓입니다.
   - `Generic(SystemUi | SansSerif | Serif | Monospace)`
   - 목록은 최대 8개입니다. 아무것도 해석되지 않으면 `Generic(SansSerif)`입니다. 없는 에셋 id는 `ProtocolError`이고, 목록의 다음 것으로 넘어갑니다.
3. `word_break: Normal | KeepAll | BreakAll`, `overflow_wrap: Normal | Anywhere | BreakWord`. CSS와 같은 뜻입니다.
   - 한국어 `Normal`은 음절 사이에서 끊을 수 있고, `KeepAll`은 공백에서만 끊습니다.
   - Compose의 기본 줄바꿈은 플랫폼마다 다르므로, Renderer가 이 값에 맞춰 줄바꿈 전략을 정합니다.
4. `tab_size: u8`(기본 8). 탭은 다음 탭 위치까지 차지합니다. 비례 글꼴에서는 Host가 탭을 공백으로 펼칠 수 없습니다.
5. `absolute_size: bool`. 참이면 시스템 글꼴 배율을 적용하지 않습니다(CSS px). 측정과 그리기에 똑같이 적용됩니다. **구현은 `fontScale = 1`인 `Density`입니다.** 글자 크기를 글꼴 배율로 나누는 방식은 쓰지 않습니다. Android 14부터 글꼴 배율이 비선형이라 나눗셈으로 되돌릴 수 없기 때문입니다. HTML 텍스트의 접근성 배율은 FR-43의 확대 배율 `k`가 맡습니다.
6. 공백 규칙: Renderer는 받은 문자열의 공백을 자르거나 접지 않습니다. 접기는 Host의 일입니다.
7. 그릴 때의 `letter_spacing`(소유자 승인 2026-10-25, 이슈 #90). 지정하지 않은 값은 NaN이고, 그러면 역할의 값을 씁니다. 명시한 0은 진짜 0이라 자간을 더하지 않습니다. 측정 요청의 `letter_spacing`(PR-2.1)과 같은 규칙이며, CSS `letter-spacing: 0`과 `normal`이 역할의 자간으로 바뀌지 않게 하려는 것입니다. 와이어의 칸은 그대로이고 값의 뜻만 정합니다.
8. 그릴 때의 `line_height`(이슈 #91). 지정하지 않은 값과 NaN은 역할의 행간(역할이 없으면 폰트 자체의 행간 normal, Compose의 `TextUnit.Unspecified`)을 씁니다. 측정 요청의 `line_height`(PR-2.1, "NaN이면 normal")와 같은 규칙이며, CSS `line-height: normal`이 역할을 가진 텍스트에는 역할의 행간으로, `TypeRole::None` 텍스트에는 폰트 자체의 행간으로 그려지게 합니다. 와이어의 칸은 그대로이고 값의 뜻만 정합니다.
9. 구간마다 크기와 자간이 다른 텍스트(소유자 승인 2026-10-25). `<p>본문 <span style="font-size:2em">큰 글자</span></p>`처럼 한 덩이 안에서 구간마다 크기가 다른 경우를 재고 그립니다. 지금은 크기와 자간이 노드 전체에 하나뿐이고, 구간이 크기를 가질 수 있는 길은 `type_role`뿐입니다. 크기가 다른 덩어리를 별도 `Text`로 쪼개면 줄바꿈이 이음매에서 끊겨 FR-26이 막으려던 문제(문단이 한 줄을 공유하지 못함)가 그대로 생기므로 쓰지 않습니다.
  - 곁 표 속성 `SpanMetrics`, 속성 태그 218입니다(이슈 #930). `SpanFonts`(116)와 같은 모양이고, 스팬 레코드는 36바이트로 그대로 둡니다. 쓰는 텍스트만 비용을 냅니다.
  - blob은 `count: u32`와 항목들이고, 항목은 16바이트입니다: `span: u32`(몇 번째 구간), `font_size: f32`(NaN이면 지정 없음, 단위 dp), `letter_spacing: f32`(NaN이면 지정 없음), `reserved: u32`(0). `absolute_size`와 `zoom`은 노드 쪽 규칙을 그대로 따릅니다. 숫자 굵기는 `bold` 플래그로 이미 되므로 이 표에 넣지 않고, 필요해지면 `reserved`를 씁니다.
  - 이 표는 `TypeRole::None`인 텍스트에서만 읽습니다. 구간에 `type_role`이 있으면 역할이 이깁니다(`SpanFonts`와 같은 규칙).
  - 구간 번호가 범위 밖이거나, 한 구간 안에서 항목이 중복되거나, 표가 버퍼 밖을 가리키면 `ProtocolError`(NFR-7)이고, 측정은 그 레코드를 `Malformed`로 돌립니다.
  - 측정과 그리기는 구간 스타일을 만드는 같은 함수(`fontSize = metrics?.fontSize ?: role...`, `letterSpacing = metrics?.letterSpacing`)를 씁니다. 그러므로 `absolute_size`, `zoom`, 글꼴 배율 규칙이 노드 크기와 똑같이 구간에도 적용됩니다.
  - 덧붙이기만 합니다. 새 속성 종류이고 스키마 해시가 바뀝니다.
10. 글자 크기의 배수로 쓰는 행간(이슈 #1139, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md), Ember D59). CSS의 단위 없는 `line-height: 1.25`처럼, 행간을 sp가 아니라 그 텍스트 글자 크기의 몇 배로 정합니다. 레이블을 글자 크기의 1.2배, 1.25배로 짜는 화면은 지금 글자 크기를 바꿀 때마다 sp 행간을 다시 계산해 보내야 하고, `Button`, `Chip`, `TextField`의 레이블에는 그 sp 행간조차 없습니다.
  - 속성 `LineHeightEm`, 속성 태그 231, 값은 `f32`(배수, 단위 없음)입니다. `Text`, `Button`(레이블), `Chip`(레이블), `TextField`(입력한 글자와 placeholder)가 받습니다. 오늘 텍스트 모양 속성을 받지 않는 위젯(`NavigationItem`, `Tabs`, 메뉴 항목)은 받지 않습니다. 메뉴 항목은 `Button`이지만 Rust API가 글자 모양 인자를 열지 않습니다.
  - 줄 하나의 높이는 배수 × 그 노드의 글자 크기입니다. 글자 크기는 그리기와 같은 규칙으로 정해진 값입니다: `font_size` 재정의, 없으면 역할의 크기, 역할이 없으면 14. Renderer는 Compose의 `TextStyle.lineHeight = x.em`으로 그립니다. 구간마다 크기가 다른 텍스트(9번)에서도 기준은 노드의 글자 크기이고, Compose 문단 스타일의 `em`과 같은 뜻입니다. 줄 상자(첫 줄과 마지막 줄을 자르는지)는 같은 노드에 sp 행간을 준 경우와 같습니다.
  - **`LineHeightEm`이 `LineHeight`(sp)보다 이깁니다.** 둘 다 오면 `LineHeightEm`을 쓰고 `LineHeight`는 무시합니다. 와이어는 둘 중 어느 것이 나중에 정해졌는지 알려 주지 않으므로 순서 대신 고정된 우선순위를 둡니다. 배수가 이기는 쪽인 것은, 배수는 글자 크기가 바뀌어도 맞는 값으로 남고 sp는 그렇지 않기 때문입니다. `LineHeightEm`이 지워지면 `LineHeight`, 그것도 없으면 역할의 행간으로 돌아갑니다.
  - 유한하고 0보다 큰 값만 배수입니다. NaN, 0, 음수, 무한대는 지정하지 않은 것과 같고 `ProtocolError`가 아닙니다. `LineHeight`가 0과 NaN을 "지정 없음"으로 읽는 것과 같은 규칙입니다. Rust API는 그런 값을 받으면 속성을 보내지 않습니다.
  - 측정(PR-2.1)의 `MeasureText` 요청 레코드가 같은 칸 `line_height_em: f32`를 96에 싣고, 레코드는 96바이트에서 **100바이트**가 됩니다. 뜻과 우선순위는 그리기와 같고(NaN 또는 0 이하이면 지정 없음), 측정과 그리기는 같은 해석 함수로 줄 높이를 정합니다. 그래서 측정한 높이와 그린 높이가 같습니다. 기존 칸의 위치는 바뀌지 않습니다.
  - `absolute_size`와 `zoom`은 글자 크기에 적용되고, 행간은 그 글자 크기의 배수이므로 따로 적용하지 않습니다.
  - Rust API: `Text`, `Button`, `Chip`, `TextField`의 함수형에 `line_height_em: impl Into<Option<f32>>`(기본 `None`)를 두고, 빌더에 `line_height_em(f32)`를 둡니다. 지정하지 않은 위젯은 지금과 같은 레코드를 보냅니다.
  - 덧붙이기만 합니다. 새 속성 종류이고 요청 레코드가 커지므로 스키마 해시가 바뀝니다.

수용 기준:
1. 같은 HTML 텍스트를 측정한 값과 그린 값이 비트 단위로 같습니다(PR-2.1 기준 1). 아래 각 경우를 모두 확인합니다.
   - 글꼴 종류 셋(에셋, 시스템, 일반)
   - 한국어 `Normal`과 `KeepAll`
   - 탭이 든 `pre`
   - `absolute_size`를 켠 텍스트와 끈 텍스트
2. 등록한 아이콘 글꼴의 사설 영역 글리프가 그 글꼴로 그려지고 크기가 0이 아닙니다(codicon 한 글자).
3. 시스템 글꼴 배율을 200%로 바꿨을 때, `absolute_size` 텍스트의 측정값과 그린 크기는 그대로이고, 역할을 가진 텍스트는 커집니다.
4. 역할을 가진 텍스트에 `font`를 보내면 무시되고 테마 글꼴로 그려집니다. 역할 원칙이 HTML 경로 밖으로 새지 않는다는 확인입니다.
5. 다섯 플랫폼과 Web에서 기준 1의 라틴 경우가 통과합니다.
6. 명시한 `letter_spacing = 0`은 역할의 자간 없이 그려지고, NaN은 역할의 값으로 그려집니다. 측정값과 그린 값이 두 경우 모두 같습니다(fr40_explicit_zero_letter_spacing_is_not_unset).
7. `SpanMetrics`가 오고 가고(곁 표 인코딩과 디코딩, 프로토콜 벡터), 범위 밖 구간 번호는 `ProtocolError`입니다(fr40_span_metrics_round_trip, fr40_span_metrics_out_of_range_is_protocol_error).
8. 본문 14와 구간 28, 구간 자간 2dp가 섞인 문단, 한국어 줄바꿈, `absolute_size`, `zoom` 1.5에서 측정한 너비, 높이, 첫 기준선, 줄 수, 마지막 줄 폭이 그린 값과 비트 단위로 같습니다(pr2_measured_text_matches_the_drawn_text의 확장). 구간의 크기는 더 크게 그려지고 구간의 자간은 구간을 넓히며, 역할을 가진 텍스트에서는 무시됩니다(fr40_span_font_size_draws_larger, fr40_span_letter_spacing_widens_the_run, fr40_span_metrics_ignored_when_text_has_a_role).
9. 그릴 때 `line_height = NaN`은 역할이 없는 텍스트에서 폰트 자체의 행간(normal)으로 그려지고, 측정한 값과 그린 값이 비트 단위로 같습니다(`fr40_normal_line_height_matches_the_drawn_text`). Rust 호스트에서 `line_height(f32::NAN)`은 NaN으로 전달되며 매 프레임 재전송되지 않습니다(`fr40_normal_line_height_does_not_reemit_every_frame`).
10. CSS 글꼴 목록의 `-apple-system`과 `BlinkMacSystemFont`는 `Generic(SystemUi)`와 같게 해석합니다([leader, 2026-12-03], 이슈 #1109). 두 이름은 Chromium이 시스템 글꼴(macOS의 SF)로 읽는 별칭이고, 지금은 `System(name)`으로 와서 같은 이름의 설치 글꼴이 없어 해석되지 않고 건너뜁니다. 그러면 목록은 `sans-serif`로 떨어져 SF의 `trak` 자간이 빠진 채로 그려집니다. 해석은 `System(name)`을 시스템 글꼴 이름으로 찾기 전에 하는 렌더러의 CSS 패밀리 해석(`cssUiFontFamily`, `systemFontFamily`)에서 하므로 모든 Host가 같은 결과를 얻습니다. 측정과 그리기는 같은 해석 함수를 쓰므로 둘 다 같습니다. `fr40_apple_system_is_set_as_system_ui`: 13px 판그램("The quick brown fox jumps over the lazy dog", 43자)을 `[System("-apple-system"), System("BlinkMacSystemFont"), Generic(SansSerif)]`로 잰 너비가 `[Generic(SystemUi)]`로 잰 너비와 같고(0.01px 이내), 자간 없이 잰 너비보다 43 x 12/2048 x 13 = 3.28px 좁습니다(허용 0.5px). macOS에서만 검사하고, `trak` 표가 없는 플랫폼에서는 두 너비가 같음만 봅니다.
11. 시스템 글꼴(SF)은 글꼴 크기에 맞춰 광학 크기 축 `opsz`를 정해 그리고 잽니다([leader, 2026-12-03], 이슈 #1109). SF는 `opsz` 17에서 96까지의 가변 글꼴이고, CoreText와 Chromium은 `opsz`를 글꼴 크기(pt)로 둡니다. 지금 렌더러는 글꼴이 불러진 상태인 `opsz` 17에 고정해 두어, 20px 이상에서 SF의 좁은 Display 설계가 아니라 Text 설계의 간격으로 그립니다. 값은 축 범위(17 이상 96 이하)로 자릅니다. 측정과 그리기는 같은 값을 쓰고, 굵기(`wght`)는 요청한 값을 그대로 둡니다. `fr40_system_ui_sets_sf_at_its_optical_size`: `system-ui` 판그램(위와 같음)의 너비를 11px, 13px, 20px에서 잰 값이, 각각 `opsz`를 그 크기로 복제한 `.AppleSystemUIFont`의 커닝된 너비에 `trak` 자간(`trak` 표의 보통 트랙, 글리프당 값/2048 x 크기)을 더한 기준값과 0.5px 이내이고, 기록해 둔 CoreText와 Chromium 너비 234.11(11px), 270.12(13px), 388.66(20px)과 1px 이내입니다. 11px의 `opsz`는 17로 자릅니다. 기준값 계산에 쓰는 `trak` 값은 11px +12, 13px -12, 20px -46 글꼴 단위(unitsPerEm 2048)입니다. macOS에서만 검사합니다. 20px 판그램은 이 변경 없이는 약 420.6px로 32px 넓습니다.
12. `LineHeightEm`이 속성 태그 231의 `Float`로 인코딩되고 왕복하며, 이름 `line_height_em`으로 찾아지고 스키마 서술의 속성 목록 끝에 있습니다(`fr15_line_height_em_round_trips`).
13. `Text`, `Button`, `Chip`, `TextField`의 `line_height_em = 1.25`가 그 노드에 `LineHeightEm=Float(1.25)` 하나를 보내고, NaN, 0, 음수는 아무것도 보내지 않으며, 지정하지 않은 위젯의 레코드는 그대로입니다(`fr15_text_takes_line_height_em`, `fr15_button_label_takes_line_height_em`, `fr15_chip_label_takes_line_height_em`, `fr15_text_field_takes_line_height_em`, `fr15_line_height_em_unset_values_send_nothing`).
14. 20sp 텍스트에 `LineHeightEm` 1.25를 주면 줄 간격(한 줄의 기준선에서 다음 줄의 기준선까지)이 25dp로 그려지고, 같은 모양을 측정한 너비, 높이, 첫 기준선, 줄 수가 그린 값과 비트 단위로 같습니다. 역할이 있는 텍스트와 역할이 없는 텍스트 둘 다 확인하고, 줄 상자를 자르지 않는 역할 없는 텍스트는 한 줄이 25dp, 두 줄이 50dp입니다(`fr40_line_height_em_measures_as_drawn`). Rust의 측정 요청이 그 배수를 96에 싣고, 테스트용 측정기가 그 줄 높이로 답합니다(`fr40_line_height_em_travels_in_the_measure_request`).
15. `LineHeight` 40sp와 `LineHeightEm` 1.25를 함께 준 20sp 텍스트는 줄 간격이 25dp이고, `LineHeightEm`이 NaN, 0, 음수이면 40dp입니다. 측정도 같습니다(`fr40_line_height_em_wins_over_line_height`).
16. 20sp 레이블에 `LineHeightEm` 1.25를 준 `Button`, `Chip`, `TextField`의 레이블이 줄 간격 25dp로 그려지고, 같은 레이블에 `LineHeight` 25sp를 준 것과 같은 높이입니다(`fr15_button_label_line_height_em_draws_25dp`, `fr15_chip_label_line_height_em_draws_25dp`, `fr15_text_field_line_height_em_draws_25dp`).

- HTML 화면의 접근성 배율(시스템 글꼴 배율을 `absolute_size` 텍스트에 어떻게 반영할지)은 아직 정하지 않았습니다. 검토 문서를 만들어 소유자가 정합니다. `absolute_size` 칸 자체는 어느 결정에서도 필요합니다.
### FR-41 Transform과 렌더러가 재생하는 애니메이션 (`Agreed`, 진행 중, 이슈 #105, PR #83)

> **현황(2026-10-25).** FR-41.1, 41.2, 41.4는 develop에 있습니다. PR #83(eeca879a)이 들어왔고, 그 PR은 PR #74(FR-42)를 포함합니다. 41.4는 FR-39 런타임이 develop에 없어 Dioxus 어댑터에 대고 구현되어 있습니다. 41.3은 `Draft`입니다.

요청한 쪽: dioxus-compose FR-34.1(CSS transform 전부, M14 10-18)과 FR-34.2(CSS transition과 animation, 혼합안). 소유자 결정(2026-10-03): `opacity`, `color`, `background-color`, `transform`은 렌더러가 Compose 애니메이션으로 재생하고, 레이아웃 속성은 나중에(M15) Host가 매 프레임 시각을 넘겨 계산합니다. 이 초안은 그중 렌더러 쪽 둘을 compose-rust 스키마에 적습니다.

전제: HTML/CSS 원소 초안(dioxus-compose `.scratch/spec-drafts/html-css-primitives.md`)의 `AbsoluteBox`(위젯 44)와 수정자 19~25(`Offset`, `RequiredSize`, `BorderEach`, `CornerEach`, `Shadow`, `Clip`, `Alpha`)가 먼저 들어간다고 봅니다. 

소유자 결정(2026-10-03):
- **2D 먼저, 3D는 다음 단계.** M14에서는 2D 아핀만 구현합니다. 3D는 FR-41.3에 다음 단계 항목으로 남깁니다. "지원하지 않음"이 아닙니다.
- **앱 작성 API에도 엽니다.** 같은 레코드를 FR-39의 compose-rust API에서 쓸 수 있습니다(FR-41.4).
- **시각은 그것이 필요한 이벤트에만 싣습니다(2026-10-03).** 소유자가 판단을 맡겼습니다: "이벤트 프레임 시각은 내가 판단이 잘 안되네. 니가 잘 판단해." 검토(모든 이벤트에 싣기, 필요한 이벤트에만, 싣지 않기)의 권장안을 리더가 채택했습니다.
  - 공통 이벤트 머리에는 시각을 싣지 않습니다. 사례마다 필요한 시계가 다르고(프레임 시각, 입력 시각, 미디어 시각), 머리 배치는 스키마 해시에 들어가지 않아 바꾸면 핸드셰이크를 지나 모든 이벤트가 깨지기 때문입니다.
  - `AnimationEvent`는 자기 시각 칸을 그대로 갖습니다. 시작 시각은 이것과 `Ready` 이벤트로 압니다.
  - 입력 시각은 FR-18 제스처(1.1)에서 `DragStart`, `DragMove`, `DragEnd`, `Scroll` payload에 더합니다.
  - **와이어에 실리는 모든 시각은 `render_frame`의 `frame_time_nanos`와 같은 단조 나노초 시계입니다.** 플랫폼이 주는 시각은 그 시계로 바꾼 뒤 싣고, 기준점을 다시 잡지 않습니다.
  - **Host의 이벤트 타입(`HostEvent`, `EventPayload`)은 1.0 전에 `#[non_exhaustive]`가 됩니다.** 그래야 1.0 뒤에 이벤트나 칸을 더하는 것이 메이저 버전 변경이 되지 않습니다. 수용 기준: 두 타입에 `#[non_exhaustive]`가 붙어 있고, 크레이트 밖의 match가 와일드카드 갈래 없이는 컴파일되지 않습니다(fr41_event_enums_are_non_exhaustive).
    - `EventPayload`는 열거형이고 `HostEvent`는 구조체입니다(`compose-rust/src/protocol.rs`, [leader, 2026-11-21]). 열거형의 `#[non_exhaustive]`는 크레이트 밖의 `match`에 와일드카드 갈래를 요구합니다. 구조체의 `#[non_exhaustive]`는 크레이트 밖에서 구조체 리터럴로 값을 만들지 못하게 하고, 크레이트 밖의 구조체 패턴에 `..`를 요구합니다. 그래서 `HostEvent`에 대한 위 기준은 크레이트 밖의 패턴이 `..` 없이는 컴파일되지 않는다는 뜻입니다.
    - 크레이트 밖에서 `HostEvent`를 만드는 길은 공개 생성자 `HostEvent::new(node_id: u32, handler_id: u64, payload: EventPayload<'a>)` 하나이고, 이 생성자는 `const fn`입니다([leader, 2026-11-21]). 생성자를 두는 이유는, `#[non_exhaustive]`가 리터럴을 막아도 크레이트 밖의 테스트나 dioxus-compose 같은 층이 이벤트를 만들 수 있어야 하기 때문입니다.

### FR-41.1 `Transform` 수정자 (`Agreed`)

노드와 그 안의 내용 전부를 2D 아핀 변환으로 그립니다. 레이아웃에는 영향을 주지 않고, 적중 판정은 변환된 모양을 따릅니다. CSS `transform`과 `transform-origin`의 계산된 값이 그대로 들어가는 자리입니다.

#### 값

- `Modifier::Transform { a, b, c, d, e, f, origin_x, origin_y }`, 모두 `f32`. 수정자 태그 26.
- 행렬은 CSS `matrix(a, b, c, d, e, f)`와 같은 뜻입니다. 열 벡터 기준으로 `x' = a·x + c·y + e`, `y' = b·x + d·y + f`입니다. `a`~`d`는 단위가 없고, `e`, `f`는 dp입니다(CSS px와 같은 단위로, `Offset`과 같은 변환을 Host가 합니다).
- **원점은 노드 크기에 대한 비율입니다.** `origin_x`, `origin_y`는 노드가 측정된 크기(CSS의 border box)에 대한 비율이고, `(0.5, 0.5)`가 가운데입니다. 고른 이유:
  - Compose의 `TransformOrigin`이 비율이므로 렌더러가 변환 없이 씁니다.
  - 노드의 크기가 렌더러에서 정해지는 경우(Host가 크기를 모르는 `weight`, `FillMaxWidth` 노드)에도 "가운데를 축으로 돈다"가 맞습니다. 크기가 바뀌어도 레코드를 다시 보낼 필요가 없습니다. CSS의 기본값(`50% 50%`)과 키워드 원점이 이 경우입니다.
  - 길이로 쓴 원점(`transform-origin: 10px 20px`)은 Host가 원점을 행렬에 접어 넣고(`T(o)·M·T(-o)`) 원점을 `(0, 0)`으로 보냅니다. 이렇게 하면 크기가 0인 상자에서도 정확합니다. 비율로는 크기가 0인 상자의 길이 원점을 나타낼 수 없기 때문입니다.
- 항등 변환은 `(1, 0, 0, 1, 0, 0)`이고 원점은 무엇이든 됩니다. 변환이 없는 노드는 이 수정자를 갖지 않는 것이 보통이지만, 애니메이션의 자리 표시(FR-41.2)로 항등 변환을 둘 수 있습니다.
- `translate`는 이 수정자로 보냅니다. `Offset`에 더하지 않습니다. 레이아웃 자리와 변환을 섞으면 적중 판정, 원점, 렌더러 재생 애니메이션이 모두 틀어집니다. 지금 dioxus-compose-html이 이동을 상자 위치에 더하는 것은 이 수정자가 들어오면 바뀌어야 합니다.

#### 와이어: 넓은 `SetModifier`

- 지금 `SetModifier` 레코드는 28바이트이고 수정자 값 칸은 `(first: u64, second: u64)` 16바이트입니다(FR-13). 이 수정자는 `f32` 여덟 개, 32바이트라 들어가지 않습니다.
- **수정자 태그가 레코드 길이를 정하게 합니다.** `SetModifier`의 길이는 `28 + 8k`이고, `k`는 수정자 태그마다 스키마에 고정됩니다. 지금 있는 수정자는 모두 `k = 0`이라 바이트가 하나도 바뀌지 않습니다. `Transform`은 `k = 2`, 44바이트입니다.

```
SetModifier, Transform (44바이트)
offset  0  tag: u16 = 3          offset  2  len: u16 = 44
offset  4  node_id: u32
offset  8  index: u16            offset 10  modifier: u16 = 26
offset 12  first:  (a: f32, b: f32)
offset 20  second: (c: f32, d: f32)
offset 28  third:  (e: f32, f: f32)
offset 36  fourth: (origin_x: f32, origin_y: f32)
```

- 두 `f32`가 `u64` 하나에 들어가는 방식은 지금의 `pack_floats`와 같습니다(첫 값이 하위 32비트).
- 태그가 요구하는 길이와 레코드의 `len`이 다르면 `ProtocolError`입니다(NFR-7).
- 코드젠의 필드 슬롯(`FieldSlot`)에 `ThirdLow`, `ThirdHigh`, `FourthLow`, `FourthHigh`가 늘어납니다. Kotlin 디코더와 Rust 인코더는 지금처럼 생성됩니다(FR-7).
- 버린 대안 둘:
  - 두 수정자로 나누기(선형 부분 4개, 이동과 원점 4개). 둘 다 16바이트에 들어가지만, 회전과 이동이 함께 바뀌면 레코드가 둘 나가서 dioxus-compose FR-34.1 수용 기준 4("변환 값만 바뀐 갱신에서 변환 수정자 하나만")를 어깁니다.
  - 값을 arena의 별도 영역에 두고 `(offset, len)`으로 가리키기(문자열과 같은 방식). 레코드 길이는 그대로지만, 고정 크기 값에 간접 참조와 범위 검사를 하나 더 붙일 이유가 없습니다.
- 같은 문제가 HTML/CSS 원소 초안에도 있습니다. `Shadow`(23)는 `f32` 넷과 `Paint` 하나로 24바이트, `BorderEach`(21)는 두께 넷과 `Paint` 넷으로 48바이트라 16바이트 칸에 들어가지 않습니다. 같은 규칙(`k`가 각각 1, 4)을 거기에도 쓰자고 제안합니다.

#### Compose 대응

- **Compose의 안정 API에는 임의 행렬을 받는 레이어가 없습니다.** `graphicsLayer`가 받는 것은 이동, 확대, 회전(Z, X, Y), 원점이고, 기울이기(skew)는 없습니다. 그리기 단계의 `withTransform { transform(matrix) }`는 임의 행렬을 그릴 수 있지만 적중 판정과 자식의 좌표가 따라오지 않으므로 쓰지 않습니다.
- **그래서 `graphicsLayer` 두 겹으로 나눕니다.** 2x2 선형 부분 `A`를 특이값 분해하면 `A = R(θ1)·S(σ1, σ2)·R(θ2)`입니다. 바깥 레이어는 `translationX = e`, `translationY = f`, `rotationZ = θ1`, `scaleX = σ1`, `scaleY = σ2`이고, 안쪽 레이어는 `rotationZ = θ2`입니다. 두 레이어 모두 `transformOrigin = TransformOrigin(origin_x, origin_y)`입니다. 두 레이어가 같은 크기의 같은 노드에 겹쳐 있으므로 합은 `T(e, f)·T(o)·A·T(-o)`이고, CSS의 `T(o)·M·T(-o)`와 같습니다.
  - 행렬식이 음수(반사, `scaleX(-1)`)이면 `σ2`가 음수입니다.
  - 기울이기가 없고 확대가 균일하면(`b = -c`, `a = d` 꼴) 한 겹으로 충분하고, 렌더러는 그때 한 겹만 씁니다. 결과는 같습니다.
  - Compose 레이어의 연산 순서(확대, 회전, 원점, 이동)에 기대는 코드는 이 분해 하나뿐이고, 한 파일에 둡니다. 순서가 다르면 아래 수용 기준 3이 바로 깨집니다.
- **행렬식이 0이면 그리지 않습니다.** CSS는 역행렬이 없는 변환을 받은 상자와 그 내용을 그리지 않습니다. 렌더러는 그 노드의 내용을 그리지 않고, 적중 판정에서도 빠집니다.
- 값에 NaN이나 무한대가 있으면 `ProtocolError`입니다.
- **레이아웃은 바뀌지 않습니다.** 측정, 배치, 형제의 자리, `ObserveSize`가 알리는 크기, `LazyColumn` 창 계산은 변환 전 상자 기준입니다. CSS와 같습니다.
- **적중 판정은 Compose가 합니다.** Compose의 포인터 입력은 노드를 찾을 때 포인터 위치를 각 `graphicsLayer`의 역행렬로 옮긴 뒤 노드의 사각형 안인지 봅니다. 그래서 체인에서 `Transform` 뒤(안쪽)에 있는 `Clickable`과 포인터 수정자는 변환된 모양으로 판정됩니다. **`Transform`보다 앞(바깥)에 둔 `Clickable`은 변환 전 사각형으로 판정되므로** Host는 `Clickable`을 `Transform` 뒤에 둡니다.
  - dioxus-compose가 클릭을 루트에서 받아 Host에서 blitz 좌표로 적중 판정하는 길을 쓴다면, 그 판정이 역행렬을 적용해야 합니다. 스키마가 약속하는 것은 Compose의 적중 판정입니다.
- **렌더러만의 상태.** 이 수정자 자체는 Host가 보낸 값 하나이고 렌더러가 따로 들고 있는 상태는 없습니다. 분해 결과(θ1, σ1, σ2, θ2)는 레코드 값에서 유도한 캐시로, `remember`의 키가 레코드 값입니다. 값이 바뀌면 레이어 속성만 갱신되고, 그 노드와 자식은 다시 측정되지 않습니다.

#### 다른 수정자와의 순서

수정자 목록은 순서대로 Compose 체인이 됩니다(FR-10). 렌더러는 순서를 바꾸지 않습니다. CSS와 같은 결과를 내는 순서는 이렇고, Host가 이 순서로 보냅니다.

```
Offset, RequiredSize, Transform, Alpha, Shadow, Background, Border/BorderEach, Clip, Clickable, 그 밖의 것
```

- `Offset`, `RequiredSize`가 `Transform`보다 바깥입니다. 상자를 먼저 제자리에 놓고 그 상자의 좌표계에서 변환해야 원점이 상자 기준이 됩니다. 순서가 반대이면 원점이 이동 전 자리를 기준으로 잡힙니다.
- `Transform`과 `Alpha`는 순서와 무관하게 같은 그림이 됩니다(불투명도와 기하 변환은 교환됩니다). 렌더러는 붙어 있는 둘을 레이어 하나로 합쳐도 되고, 합치지 않아도 됩니다. `Alpha`는 HTML 초안대로 묶음 전체에 한 번 적용됩니다(`graphicsLayer`의 오프스크린 합성).
- `Clip`은 `Transform` 안쪽입니다. CSS의 `overflow: hidden`이 만드는 자르기 영역은 상자와 함께 돌아갑니다. 조상의 `Clip`은 조상의 좌표계에서 변환된 자식을 자릅니다. 둘 다 체인 순서가 그대로 만들어 줍니다.
- `Shadow`와 `Background`, `Border`도 `Transform` 안쪽입니다. CSS에서 그림자와 테두리는 상자와 함께 변환됩니다. `graphicsLayer`는 기본으로 자르지 않으므로(`clip = false`) 상자 밖으로 번지는 그림자도 그대로 그려집니다.
- 한 목록에 `Transform`이 둘 이상이면 바깥 것부터 차례로 곱해집니다. 오류는 아니지만 Host는 하나로 합쳐 보냅니다.
- 쌓임 순서(`z-index`, 변환이 만드는 쌓임 맥락)는 HTML 초안대로 Host가 `AbsoluteBox`의 자식 순서로 풉니다. 이 수정자는 순서를 바꾸지 않습니다.

수용 기준:
1. `Transform` 수정자가 44바이트 `SetModifier`로 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 프로토콜 벡터). 기존 수정자 0~25의 벡터는 바이트 하나도 바뀌지 않습니다(`fr41_transform_round_trips`, `fr41_existing_modifier_vectors_are_unchanged`).
2. 태그가 요구하는 길이와 다른 `SetModifier`, 값에 NaN이나 무한대가 든 `Transform`은 `ProtocolError` 이벤트가 되고 프로세스가 중단되지 않습니다.
3. `rotate(15deg)`, `scale(1.5)`, `skewX(10deg)`, `scaleX(-1)`, 그리고 셋을 곱한 행렬 각각을 원점 `(0, 0)`과 `(0.5, 0.5)`로 단 100x40dp 상자에서, 네 꼭짓점의 `LayoutCoordinates.localToRoot` 결과가 행렬을 직접 적용한 값과 0.01dp 안에서 같습니다. 데스크톱 렌더러 테스트입니다.
4. 변환된 노드의 측정 크기, 형제의 자리, `ObserveSize`가 알리는 크기가 변환이 없을 때와 같습니다.
5. 100x40dp 상자를 가운데 기준으로 45도 돌리고 `Clickable`을 `Transform` 뒤에 둔 노드에서, 마우스로 원래 사각형의 꼭짓점 근처(로컬 `(3, 3)`)를 누르면 `Clicked`가 오지 않고, 가운데를 누르면 오며, 원래 사각형 밖이지만 돌아간 모양 안인 점을 누르면 옵니다.
6. 돌아간 상자 안의 `Text`와 자식 상자가 함께 돌아가 그려집니다(스크린숏 테스트).
7. `[Transform, Clip]`에서 자르기 영역이 함께 돌아가고, `[Transform, Alpha]`와 `[Alpha, Transform]`의 그림이 픽셀 단위로 같습니다.
8. 행렬식이 0인 변환(`scale(0)`)을 받은 노드는 아무것도 그리지 않고, 그 자리를 눌러도 `Clicked`가 오지 않습니다.
9. 변환 값만 바뀐 갱신은 그 노드의 `SetModifier` 하나만 싣고, 렌더러에서 그 노드와 자식이 다시 측정되지 않습니다(측정 횟수 계측).

---

### FR-41.2 렌더러가 재생하는 애니메이션 (`Agreed`)

Host가 애니메이션 하나를 한 번 기술하면, 렌더러가 자기 프레임 클록으로 끝까지 재생합니다. 재생하는 동안 Host로 가는 호출은 없습니다(D5: 애니메이션 상태는 렌더러). 대상은 레이아웃에 영향이 없는 다섯, `Alpha`, `Color`, `Background`, `Transform`, `BorderColor`입니다. 레이아웃 컨테이너의 `Color`는 그 안의 글자가 물려받는 색입니다(CSS `color`의 상속). 그래서 컨테이너 하나에 건 애니메이션 하나가 그 안의 글자를 모두 다시 칠합니다.

#### FR-24와의 관계

13.7과 FR-24는 "Host가 길이와 곡선을 보내면 디자인 시스템이 모션을 정한다는 원칙이 무너진다"는 이유로 애니메이션 스펙을 스키마에서 뺐고, 모션을 역할(`MotionRole`)로 말하게 했습니다. 이 항목은 그 원칙을 뒤집지 않습니다. 색에서 `Paint::Role`이 기본이고 `Paint::Literal`이 탈출구이듯, **모션에서도 역할이 기본이고 이 레코드는 탈출구입니다.** CSS로 쓴 화면은 길이와 곡선을 화면의 저자가 이미 정했고, 디자인 시스템이 그것을 바꾸면 Chromium과 같은 화면이라는 FR-34의 약속이 깨집니다. 같은 노드의 같은 속성에 이 레코드가 효력을 가진 동안에는 `Motion` 역할의 보간보다 이 레코드가 우선합니다.

#### 수정자가 아니라 명령 레코드

애니메이션은 수정자(태그 27)가 아니라 새 Mutation 두 개, `StartAnimation`(Mutation 태그 18)과 `ControlAnimation`(19)입니다. 이유:

- **값이 아니라 사건입니다.** 수정자는 선언된 값이고 Host의 diff는 같은 값을 다시 보내지 않습니다. CSS에서는 같은 transition이 같은 값으로 다시 시작될 수 있습니다(올렸다 내렸다 다시 올린 hover). 값으로 두면 두 번째 시작이 diff에서 사라집니다. 명령은 보낸 만큼 시작합니다.
- **열쇠가 자리 번호가 아닙니다.** 수정자는 목록의 자리(`index`)로 식별되므로, 앞에 수정자 하나가 끼면 뒤의 수정자가 다시 나갑니다. 애니메이션이 그것을 "새로 시작"으로 읽으면 진행이 처음으로 돌아갑니다. 명령의 열쇠는 `(node, property, slot)`이라 목록이 바뀌어도 그대로입니다.
- **기준값과 애니메이션은 다른 것입니다.** CSS에서 애니메이션은 속성의 바탕값(underlying value)을 덮어쓰는 것이고, 끝나면(fill이 없으면) 바탕값이 다시 보입니다. 바탕값은 지금처럼 수정자와 속성이 들고, 애니메이션은 그 위에 얹힙니다. 둘을 같은 칸에 넣으면 이 구분을 잃습니다.
- **길이가 가변입니다.** 키프레임 수와 변환 함수 수에 따라 레코드가 104바이트에서 수백 바이트입니다. 고정 칸인 수정자 값에 넣으면 FR-13의 값 모델이 무너집니다.
- 대가: Mutation 태그 둘, 이벤트 태그 하나, 렌더러의 애니메이션 표 하나. 경계 진입점(PR-2)은 늘지 않습니다. 모두 지금 배치를 타고 같은 호출 안에서 적용됩니다(PR-1). 큐가 아닙니다.

#### 대상과 바탕값

| `property` | 값 | 바탕값을 들고 있는 자리 | 그리는 단계 |
|---|---|---|---|
| `Alpha = 1` | `f32` | 그 노드의 첫 `Alpha` 수정자(25) | `graphicsLayer { alpha }` |
| `Color = 2` | `Paint` | 그 노드의 `color` 속성(`Text` 등 `color` 속성이 있는 위젯, 그리고 레이아웃 컨테이너) | 그리기 단계에서 읽는 색(`BasicText`의 `ColorProducer`). 컨테이너의 색은 `CompositionLocal`로 내려가는 `ColorProducer`이고, 자기 `color`가 없는 `Text`가 그것을 읽습니다 |
| `Background = 3` | `Paint` | 그 노드의 첫 `Background` 수정자(7) | `drawBehind`에서 읽는 색 |
| `Transform = 4` | 변환 함수 목록 | 그 노드의 첫 `Transform` 수정자(26) | `graphicsLayer` 두 겹(FR-41.1) |
| `BorderColor = 5` | `Paint` | 그 노드의 첫 `Border` 수정자(14) 또는 첫 `BorderEach` 수정자(21) | 테두리를 그리는 `drawWithCache`에서 읽는 색. 네 변을 모두 그 색으로 칠합니다 |

- **애니메이션은 바탕값을 가진 자리에서 그려집니다.** 수정자는 순서가 뜻을 가지므로(FR-41.1의 순서), 애니메이션된 `Transform`이 체인의 어디에 끼는지가 정해져 있어야 합니다. 그래서 `Alpha`, `Background`, `Transform` 애니메이션은 같은 종류의 수정자가 이미 그 노드에 있어야 하고, 렌더러는 그 첫 수정자의 자리에서 값을 바꿔 그립니다. CSS에 바탕값이 없으면 Host가 항등값(`Alpha(1)`, 투명 `Background`, 항등 `Transform`)을 둡니다.
  - 확인 시점은 배치 전체를 적용한 뒤입니다. 같은 배치 안에서 `StartAnimation`이 바탕 수정자보다 먼저 와도 됩니다.
  - 배치를 다 적용한 뒤에도 그 자리가 없거나, `Color` 대상인데 그 위젯에 `color` 속성이 없거나(레이아웃 컨테이너는 있습니다), `BorderColor` 대상인데 그 노드에 `Border`도 `BorderEach`도 없으면 `ProtocolError`입니다.
  - 나중의 `SetModifier`가 그 자리를 없애면(다른 종류로 바꾸거나 `Empty`로) 그 노드의 그 속성 애니메이션은 모두 조용히 취소됩니다. Host가 그렇게 보냈으므로 Host는 이미 압니다.
- **글자는 컨테이너의 색을 물려받습니다.** 레이아웃 컨테이너(`Column`, `Row`, `Box`, `FileDropTarget`, `AbsoluteBox`, `ScrollColumn`, `ScrollRow`, `LazyColumn`, `LazyRow`, `LazyGrid`)는 `color` 속성을 받습니다. 그 색은 CSS `color`처럼 안의 모든 글자에 상속됩니다. 자기 `color`가 없는 `Text`는 가장 가까운 컨테이너의 색으로 그려지고, 자기 `color`가 있는 `Text`는 그 색을 지킵니다. 어느 컨테이너에도 색이 없으면 지금처럼 디자인 시스템의 글자 색입니다. 정적인 `SetProp`과 `Color` 애니메이션이 같은 길로 내려갑니다. 렌더러는 컨테이너마다 `ColorProducer`를 `CompositionLocal`로 내려 주고, 글자는 그리기 단계에서 그것을 읽습니다. 그래서 컨테이너의 색이 바뀌거나 재생되는 동안 안의 글자는 다시 구성되지 않고, 글자마다 레코드가 나가지 않습니다.
- **테두리 색은 요소 하나에 레코드 하나입니다.** `BorderColor`는 네 변의 색을 한꺼번에 바꿉니다. 변마다 다른 색으로 끝나는 전환은 `BorderEach`의 바탕값을 바꾸는 것으로 표현하고, 재생은 한 색입니다. 너비는 바꾸지 않습니다(레이아웃 속성).
- **값을 그리기 단계에서만 바꿉니다.** 렌더러는 매 프레임 상태 하나를 쓰고, 그 상태는 `graphicsLayer {}` 블록이나 그리기 람다 안에서만 읽힙니다. 그래서 재생 중에 그 노드는 다시 구성(recomposition)되지도, 다시 측정되지도 않습니다. `Color`도 글자를 다시 배치하지 않습니다.

#### `StartAnimation` (Mutation 태그 18)

```
머리 52바이트
offset  0  tag: u16 = 18            offset  2  len: u16
offset  4  node_id: u32
offset  8  animation_id: u32        Host가 붙이는 이름. 이벤트가 그대로 돌려줍니다
offset 12  property: u8             Alpha=1, Color=2, Background=3, Transform=4, BorderColor=5, Transform3D=6(FR-41.2.1)
offset 13  slot: u8                 같은 노드·속성 안의 우선순위. 클수록 위
offset 14  direction: u8            Normal=1, Reverse=2, Alternate=3, AlternateReverse=4
offset 15  fill: u8                 None=1, Forwards=2, Backwards=3, Both=4
offset 16  play_state: u8           Running=1, Paused=2
offset 17  interpolation: u8        색만: SrgbPremultiplied=1, Oklab=2. 그 밖은 0
offset 18  keyframe_count: u16      2 이상
offset 20  start_time_nanos: u64    렌더러 프레임 클록 기준. 0이면 "이 배치가 처음 그려지는 프레임"
offset 28  delay_ms: f32            음수 허용(CSS와 같이 중간부터 시작)
offset 32  duration_ms: f32         0 이상
offset 36  iterations: f32          0 이상, +∞ 허용(infinite)
offset 40  origin_x: f32            Transform만. 노드 크기에 대한 비율(FR-41.1과 같음). 그 밖은 0
offset 44  origin_y: f32
offset 48  events: u8               받고 싶은 이벤트의 비트(아래). 0이면 아무 이벤트도 오지 않습니다
offset 49  reserved: u8 × 3
뒤이어 키프레임 keyframe_count개
```

키프레임 하나:

```
offset  0  offset: f32              0..1, 앞 키프레임 이상. 첫 키프레임은 0, 마지막은 1
offset  4  timing: u8               Linear=1, CubicBezier=2, Steps=3, Spring=4. 다음 키프레임까지의 구간에 씁니다
offset  5  jump: u8                 Steps만: JumpStart=1, JumpEnd=2, JumpNone=3, JumpBoth=4
offset  6  flags: u16               비트 0 FromPresented(첫 키프레임만, 아래)
offset  8  p1..p4: f32 × 4          CubicBezier: x1, y1, x2, y2. Steps: p1에 단계 수 n(u32 그대로). Spring: p1 stiffness, p2 damping ratio, p3·p4는 0
offset 24  값                        property에 따라
```

| `property` | 키프레임의 값 | 키프레임 크기 |
|---|---|---|
| `Alpha` | `f32` | 28바이트 |
| `Color`, `Background` | `Paint`(`u64`, 13.1과 같은 인코딩) | 32바이트 |
| `Transform` | `count: u16`, `reserved: u16`, 변환 함수 `count`개(각 28바이트) | `28 + 28·count`바이트 |
| `Transform3D` | `f32` 열여섯 칸, FR-41.3의 `m`과 같은 순서(열 우선) | 88바이트 |

변환 함수 하나는 `kind: u32`와 `f32` 여섯 칸(28바이트)입니다. 쓰지 않는 칸은 0입니다.

| `kind` | 함수 | 칸 |
|---|---|---|
| 1 | `Translate` | x, y (dp) |
| 2 | `Rotate` | 각도(도). 360도로 접지 않습니다. 0에서 720까지는 두 바퀴입니다 |
| 3 | `Scale` | sx, sy |
| 4 | `Skew` | x축 각도, y축 각도(도) |
| 5 | `Matrix` | a, b, c, d, e, f |

- **변환은 행렬이 아니라 함수 목록으로 보냅니다.** 행렬로는 `rotate(0)`에서 `rotate(360deg)`로 가는 애니메이션을 나타낼 수 없습니다. 두 끝이 같은 행렬이기 때문입니다. `rotate(0) translateX(100px)`에서 `rotate(360deg) translateX(100px)`로 가는 공전도 행렬 보간과 다르게 움직입니다. CSS가 함수 단위로 보간하므로 같은 것을 보냅니다.
- **목록 맞추기는 Host가 합니다.** 한 애니메이션의 모든 키프레임은 같은 길이, 같은 순서, 같은 종류의 함수 목록이어야 합니다. CSS의 규칙대로 짧은 쪽을 항등 함수로 채우거나, 종류가 맞지 않으면 키프레임마다 `Matrix` 하나로 접는 일은 Host(stylo)가 이미 하는 일이고, 렌더러는 그 결과를 받습니다. 모양이 다르면 `ProtocolError`입니다.
- 렌더러의 보간은 같은 자리의 함수끼리 칸마다 선형입니다. `Matrix`끼리는 CSS Transforms 1의 2D 행렬 분해(이동, 확대, 각도, 나머지 행렬)로 분해해 보간하고 다시 합칩니다. 보간한 목록을 곱한 행렬이 FR-41.1의 두 겹 레이어로 그려지므로 적중 판정도 그 순간의 모양을 따릅니다.
- 백분율 이동(`translateX(50%)`)은 Host가 계산된 상자 크기로 dp로 바꿔 보냅니다. 재생 중에 상자 크기가 바뀌면 Host가 같은 `animation_id`, 같은 `start_time_nanos`로 다시 보내 진행을 이어 갑니다.
- 색 보간: `SrgbPremultiplied`는 CSS의 기존 색 문법(`rgb()`, `#hex`, 이름 색)이 쓰는 방식이고, `Oklab`은 CSS Color 4의 새 문법 기본값입니다. Compose의 `lerp(Color, Color)`는 Oklab이라 앞의 것에 그대로 쓸 수 없습니다. 보간 뒤 채널은 0..1로 자릅니다. `Paint::Role`은 매 프레임 그때의 테마로 풀어서 보간하므로, 재생 중에 테마가 바뀌면 다음 프레임부터 새 테마의 색을 향합니다.
- `Alpha`는 보간 뒤 0..1로 자릅니다(베지어가 범위를 넘을 수 있습니다).
- CSS `linear()` 시간 함수는 Host가 그 꺾임점마다 키프레임을 넣어 `Linear` 구간들로 바꿔 보냅니다. 함수 목록과 색과 `Alpha`에서는 결과가 같습니다. `Matrix`를 포함한 목록에서는 분해 보간이 구간마다 다시 시작되므로 아주 작게 다를 수 있고, 그 차이는 수용 기준 4의 허용치로 잽니다.

**시간 모델.** Web Animations Level 1의 시간 모델을 그대로 따릅니다. 앞(before), 활성(active), 뒤(after) 단계, 활성 길이(`duration × iterations`, 0 × ∞ = 0), 반복 진행과 방향, `steps()`의 before flag까지 같습니다. 렌더러는 `(레코드, 시각) → 값`인 순수 함수 하나로 이것을 구현하고, Compose의 `AnimationSpec`(`tween`, `repeatable`)에 맡기지 않습니다. `repeatable`은 소수 반복 횟수(2.5회), fill 모드, 음수 지연, 점프 항을 나타낼 수 없기 때문입니다. 시계는 Compose의 프레임 클록(`withFrameNanos`)이고, 베지어는 Compose의 `CubicBezierEasing`을 씁니다. "Compose 애니메이션으로 재생"은 이 뜻입니다. 프레임 클록과 레이어 상태는 Compose의 것이고, CSS의 시간 규칙은 그 위의 함수 하나입니다.

**열쇠와 겹침: `(node_id, property, slot)`.**
- 같은 열쇠로 `StartAnimation`이 다시 오면 앞의 것을 버리고 새것으로 바꿉니다. 이벤트는 오지 않습니다. 바꾼 것은 Host이므로 `transitioncancel`은 Host가 스스로 냅니다.
- `slot`은 한 속성에 여러 애니메이션이 동시에 걸리는 CSS의 경우를 위한 것입니다. 효력이 있는(활성이거나 fill로 값을 붙들고 있는) 것 중 `slot`이 가장 큰 것의 값이 보이고, 효력이 있는 것이 없으면 바탕값이 보입니다. CSS에서 animation이 transition을 덮고(transition은 slot 0, animation은 1부터), `animation-name` 목록의 뒤쪽이 앞쪽을 덮는 것(`animation-composition: replace`)이 이것으로 그대로 됩니다. Host가 끝나는 시점마다 다시 보낼 필요가 없습니다.
- 열쇠를 노드와 속성 둘로만 두면 이 경우마다 Host가 끝 이벤트를 받아 다음 것을 다시 보내야 하고, 그 사이 한 프레임 동안 바탕값이 비칩니다. 그래서 1바이트를 더했습니다.

**FromPresented.** 첫 키프레임의 `flags` 비트 0이 켜져 있으면 그 키프레임의 값은 무시하고, 새 애니메이션이 시작하는 프레임에 그 노드·속성에서 **애니메이션이 보이고 있던 값**(어느 slot이든)을 씁니다. 그 노드·속성에서 재생 중인 애니메이션이 없으면 플래그를 무시하고 첫 키프레임의 값을 씁니다. 같은 배치의 `SetModifier`가 바탕값을 이미 끝 값으로 바꿔 두었으므로, 바탕값에서 시작하면 transition이 끝에서 끝으로 재생되기 때문입니다. CSS transition이 진행 중에 목표가 바뀌면 지금 보이는 값에서 새 transition이 시작하는데, 지금 보이는 값을 아는 것은 렌더러뿐이기 때문입니다. 이것으로 되돌림에 튐이 없습니다.
- CSS의 "되돌림 단축"(진행 중인 transition을 출발값으로 되돌릴 때 길이를 진행한 만큼 줄이는 규칙)은 Host가 길이를 줄여 보냅니다. Host는 자기가 보낸 레코드와 시작 시각(아래 `Ready` 이벤트, 또는 자기가 정한 시각)을 알고, 되돌리는 시각을 마지막 `render_frame`의 `frame_time_nanos`에서 자기 단조 시계로 경과한 만큼 더해 추정합니다. 추정 오차는 한 프레임 이하이고, 튐은 FromPresented가 막으므로 오차는 길이에만 나타납니다.

**시작 시각.**
- `start_time_nanos`는 렌더러 프레임 클록의 값입니다. `render_frame`의 `frame_time_nanos`와 같은 단조 시계입니다(PR-3 개정의 그 시계).
- 0이면 렌더러가 이 배치를 처음 그리는 프레임의 시각으로 정합니다. CSS의 transition과 animation이 시작하는 방식(스타일이 바뀐 다음 프레임)과 같습니다. Host가 그 값을 알아야 하면 `Ready` 이벤트를 요청합니다.
- 0이 아니면 그 시각에 시작한 것으로 보고 그만큼 진행된 자리부터 그립니다. 끝난 애니메이션을 다시 보내 이어 가거나(위의 백분율 이동), 여러 노드를 같은 박자로 맞출 때 씁니다.

**재생 상태와 시각 정지.** CSS `animation-play-state: paused`로 처음부터 멈춘 애니메이션은 `play_state = Paused`로 보냅니다. 그 경우 지연 전(앞 단계)에서 멈춰 있습니다.

#### `ControlAnimation` (Mutation 태그 19)

```
24바이트
offset  0  tag: u16 = 19            offset  2  len: u16 = 24
offset  4  node_id: u32
offset  8  animation_id: u32
offset 12  property: u8             offset 13  slot: u8
offset 14  op: u8                   Pause=1, Resume=2, Cancel=3
offset 15  reserved: u8
offset 16  at_time_nanos: u64       0이면 이 배치가 처음 그려지는 프레임
```

- `Pause`는 그 시각의 진행에서 멈춥니다. `Resume`은 멈춘 만큼 시작 시각을 뒤로 밀고 이어 갑니다. Host는 같은 계산으로 보이는 값을 언제든 다시 셀 수 있습니다.
- `Cancel`은 표에서 지웁니다. 바탕값(또는 다른 slot)이 다음 프레임부터 보입니다. 이벤트는 오지 않습니다.
- 열쇠가 표에 없거나 `animation_id`가 지금 것과 다르면 아무 일도 하지 않습니다. fill 없이 이미 끝나 지워진 애니메이션을 Host가 뒤늦게 멈추거나 취소하는 것은 정상 경로라 오류가 아닙니다.
- 노드가 `Remove`되면 그 노드의 애니메이션이 모두 지워지고 이벤트는 오지 않습니다. `Move`는 영향이 없습니다(열쇠가 노드 id입니다).

#### 바탕값의 나중 `SetModifier`

- 같은 속성의 바탕값을 바꾸는 `SetModifier`(또는 `Color`의 `SetProp`)는 **애니메이션을 취소하지 않습니다.** 바탕값만 바꿉니다. 애니메이션이 효력을 가진 동안 화면은 그대로이고, 효력이 끝나면(fill이 없어 끝나거나 취소되면) 새 바탕값이 보입니다. CSS의 cascade와 같습니다.
- `fill: Forwards`나 `Both`로 끝 값을 붙들고 있는 애니메이션은 바탕값이 바뀌어도 계속 끝 값을 보입니다. CSS와 같고, 풀려면 Host가 `Cancel`합니다.
- CSS transition의 보통 흐름은 이렇습니다. 속성이 바뀌면 Host는 새 바탕값의 `SetModifier`와 `StartAnimation`(첫 키프레임 FromPresented 또는 앞 값, 마지막 키프레임 새 값, fill 없음, slot 0)을 같은 배치에 보냅니다. 재생이 끝나면 애니메이션이 사라지고 같은 값인 바탕값이 이어서 보이므로 경계에서 튐이 없습니다.
- `Transform`의 바탕 수정자가 애니메이션 도중 바뀌어도 애니메이션의 원점은 레코드의 원점입니다.

#### Host가 보는 것: `AnimationEvent` (이벤트 태그 31)

`events` 비트로 요청한 것만 옵니다. 0이면 재생이 끝날 때까지 Host로 가는 호출이 하나도 없습니다.

| 비트 | 종류 | 언제 | CSS 이벤트 |
|---|---|---|---|
| 1 | `Ready = 1` | 시작 시각이 정해진 프레임(`start_time_nanos = 0`일 때) | (Host가 시각을 알기 위한 것) |
| 2 | `Active = 2` | 앞 단계에서 활성 단계로 들어간 프레임(지연이 끝남. 음수 지연이면 첫 프레임) | `transitionstart`, `animationstart` |
| 4 | `Iteration = 3` | 반복 번호가 바뀐 프레임. 한 프레임에 여러 번 넘어가도 한 번 | `animationiteration` |
| 8 | `End = 4` | 활성 단계가 끝난 프레임 | `transitionend`, `animationend` |

```
40바이트
offset  0  tag: u16 = 31            offset  2  len: u16 = 40
offset  4  node_id: u32             offset  8  handler_id: u64 = 0
offset 16  animation_id: u32
offset 20  kind: u8                 offset 21  property: u8
offset 22  slot: u8                 offset 23  reserved: u8
offset 24  iteration: u32           그 시점의 반복 번호
offset 28  elapsed_ms: f32          CSS 이벤트의 elapsedTime과 같은 값(지연 제외, 활성 시간 기준)
offset 32  time_nanos: u64          그 사건이 일어난 프레임 시각(Ready면 정해진 시작 시각)
```

- 사건은 프레임마다 값을 계산한 뒤, 그리기 전에 `dispatch_event`로 하나씩 보냅니다(PR-1). 돌아온 배치는 같은 프레임 안에서 적용되므로, `animationend` 핸들러가 다음 애니메이션을 시작해도 한 프레임이 비지 않습니다.
- `transitionrun`과 `transitioncancel`, `animationcancel`은 Host가 스스로 압니다(자기가 보내거나 지운 것). 그래서 렌더러에서 오지 않습니다.
- 창이 멈춰 프레임 클록이 서 있다 돌아오면 첫 프레임에 그 사이의 사건이 합쳐서 옵니다(`Iteration` 한 번, `End` 한 번).

#### 프레임과 비용

- 렌더러는 표에 활성이거나 앞 단계인 애니메이션이 하나라도 있으면 프레임을 계속 요청하고, 모두 끝나거나 fill로 멈춘 값만 남으면 더 요청하지 않습니다. 멈춘 화면은 프레임을 만들지 않습니다.
- 값은 그 순간 구성되어 있는 노드에만 씁니다. `LazyColumn` 창 밖으로 나간 노드의 애니메이션은 표에 남고, 다시 들어오면 그 시각의 값으로 나타납니다. 시간 기반이라 따로 맞출 것이 없습니다. 사건은 구성 여부와 무관하게 표에서 계산합니다.
- 프레임당 렌더러 작업: 애니메이션마다 순수 함수 한 번과 상태 쓰기 하나, `Transform`이면 특이값 분해 한 번. 정상 상태에서 힙 할당은 없습니다(레코드는 받을 때 미리 할당한 구조에 복사합니다).
- 프레임당 Host 작업: 0. 요청한 이벤트가 있을 때만 그 사건 수만큼 `dispatch_event`.
- 렌더러가 들고 있는 메모리: 애니메이션 하나당 받은 레코드 크기 정도(대략 100~500바이트).

#### 모션 감소: `ReducedMotionChanged` (이벤트 태그 32)

dioxus-compose FR-34.2 수용 기준 5(`prefers-reduced-motion`)는 Host가 미디어 쿼리를 계산하므로, Host가 시스템 설정을 알아야 합니다. 지금 스키마에는 그 값이 Host로 가는 길이 없습니다(FR-24는 렌더러 안에서만 씁니다). 이것 없이는 그 기준을 지킬 수 없으므로 여기에 같이 넣습니다.

- 이벤트 `ReducedMotionChanged`, `node_id = 0`, `handler_id = 0`, 페이로드 `state: u32`(`Off = 1`, `On = 2`, `Unknown = 3`), 20바이트. 모르는 값은 `ProtocolError`입니다.
- `NotificationPermissionChanged`(FR-36)와 같은 규칙입니다. 렌더러가 시작 후 한 번, 그리고 값이 바뀔 때만 보냅니다. Host API는 `use_reduced_motion()`입니다.
- 읽는 곳: macOS `NSWorkspace.accessibilityDisplayShouldReduceMotion`, iOS `UIAccessibility.isReduceMotionEnabled`, Windows `SPI_GETCLIENTAREAANIMATION`, GNOME `org.gnome.desktop.interface enable-animations`, KDE `AnimationDurationFactor`, Android `ANIMATOR_DURATION_SCALE`, Web `matchMedia('(prefers-reduced-motion: reduce)')`. FR-24가 이미 읽는 값이면 같은 값을 씁니다.
- **렌더러는 `StartAnimation`에 모션 감소를 적용하지 않습니다.** 무엇을 줄일지는 CSS(Host)가 정합니다. FR-24의 `Motion` 역할은 지금처럼 렌더러가 `Instant`로 해석합니다.

#### 스프링 구간 (`Agreed`, 이슈 #552, [leader, 2026-11-22])

`Timing::Spring { stiffness, damping_ratio }`는 Compose `spring()`의 곡선으로 한 구간을 잽니다. 시간 모델은 그대로 Web Animations Level 1이고, 스프링은 그 안의 타이밍 함수 하나입니다. 그래서 반복, 방향, fill, 지연, 이벤트, `Pause`는 다른 타이밍과 똑같이 동작합니다.

- **곡선**: 질량 1, 처음 속도 0, 0에서 1로 가는 감쇠 진동자의 위치 `x(t)`입니다(Compose `SpringSimulation`과 같은 식: 감쇠비 1 미만은 진동, 1은 임계 감쇠, 1 초과는 과감쇠). 구간의 진행도 `u`(0..1)는 시간 `t = u · T`로 바뀌고, `T`는 그 스프링이 1에서 0.001 안으로 들어와 머무는 시간입니다(Compose `estimateAnimationDurationMillis`와 같은 정의, 가시 임계값 0.001). `u = 1`에서는 정확히 1입니다. `T`는 렌더러가 p1과 p2로 직접 계산하고 와이어에 싣지 않습니다.
- **길이 규칙**: `duration_ms`는 지금처럼 레코드에 있습니다. 스프링이라고 길이가 없어지지 않는 이유는, 길이를 없애면 반복과 이벤트와 `elapsed_ms`의 정의가 모두 바뀌기 때문입니다. Rust 작성 API의 `AnimationSpec::spring(stiffness, damping_ratio)`는 `duration_ms`를 `T`(밀리초)로 채웁니다. 그래서 그 기본값으로는 Compose `spring()`과 같은 속도로 움직입니다. Host가 다른 길이를 보내면 같은 곡선이 그 길이로 늘거나 줄어듭니다.
- **넘침**: 감쇠비 1 미만이면 값이 끝 값을 넘었다가 돌아옵니다. 보간은 넘친 진행도로 바깥까지 이어집니다. `Alpha`는 0..1로, 색은 각 성분을 그 색 공간의 범위로 자릅니다. `Transform`과 `Transform3D`는 자르지 않습니다. `cubic-bezier`의 y가 1을 넘을 때와 같습니다.
- **오류**: stiffness나 damping ratio가 유한한 양수가 아니거나, p3·p4나 `jump`가 0이 아니면 `ProtocolError`입니다.
- **웹과 CSS**: CSS에는 스프링 타이밍이 없으므로 dioxus-compose의 CSS 경로는 이 값을 만들지 않습니다. 웹 렌더러는 같은 Kotlin 해석기를 쓰므로 데스크톱과 같은 곡선입니다.
- 와이어 추가분은 열거값 하나(`TimingKind::Spring = 4`)이고 레코드 크기는 바뀌지 않습니다. 스키마 해시는 움직입니다.

수용 기준(스프링):

S1. `Spring` 키프레임이 든 `StartAnimation`이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 프로토콜 벡터에 새 레코드로 붙고, 기존 레코드의 바이트는 바뀌지 않습니다, `fr41_spring_timing_round_trips`). 양수가 아닌 stiffness, NaN damping ratio, 0이 아닌 p3는 `ProtocolError`입니다(`fr41_spring_with_invalid_parameters_is_a_protocol_error`).
S2. 시간 모델 표 테스트: stiffness 1500·감쇠비 1에서 `u = 0`은 0, `u = 1`은 1이고 그 사이는 단조 증가입니다. 감쇠비 0.5에서는 1을 넘는 지점이 있습니다. 여러 `u`에서 값이 같은 스프링의 Compose `SpringSimulation` 위치와 0.001 안에서 같습니다(`fr41_spring_easing_matches_compose_spring`).
S3. `AnimationSpec::spring`이 채운 `duration_ms`가 렌더러가 계산한 `T`와 1ms 안에서 같습니다(Rust와 Kotlin 각각의 표 테스트, 같은 표).
S4. 렌더러 테스트(테스트 시계): `Alpha` 0에서 1로 가는 감쇠비 0.5 스프링이 재생 중 1을 넘는 진행도에서도 보이는 알파는 1이고, 끝난 뒤 값은 정확히 1입니다(`fr41_spring_alpha_is_clamped_while_it_overshoots`).

수용 기준:
1. `StartAnimation`(다섯 속성 각각, `Transform`은 다섯 함수 종류 각각과 함수 셋짜리 목록), `ControlAnimation`, `AnimationEvent`, `ReducedMotionChanged`가 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 프로토콜 벡터, `fr41_start_animation_round_trips`, `fr41_border_color_animation_round_trips` 등). `BorderColor` 레코드는 벡터의 기존 레코드 뒤에 붙고, 기존 레코드의 바이트는 하나도 바뀌지 않습니다.
2. 다음은 모두 `ProtocolError` 이벤트가 되고 프로세스가 중단되지 않습니다: 모르는 열거값, 키프레임 2개 미만, 오프셋이 0에서 시작하지 않거나 1로 끝나지 않거나 줄어드는 것, 음수 길이, NaN 또는 음수 반복 횟수, 키프레임마다 다른 변환 함수 목록, `len`과 맞지 않는 키프레임 수, 배치를 다 적용한 뒤에도 바탕 수정자가 없는 대상, `color` 속성이 없는 위젯(예: `Spacer`)의 `Color`, `Border`와 `BorderEach`가 모두 없는 노드의 `BorderColor`. 레이아웃 컨테이너의 `Color`는 오류가 아닙니다(`fr41_an_animation_needs_its_underlying_modifier_after_the_batch`).
3. 시간 모델 함수의 표 테스트: `linear`, `ease`(0.25, 0.1, 0.25, 1)의 0.5 지점, `steps(4)`의 네 점프 항 각각의 경계 값(before flag 포함), 반복 2.5회와 네 방향, 음수 지연, 네 fill 모드의 앞·뒤 단계 값, 무한 반복, 길이 0. 기대값은 Web Animations Level 1의 식으로 계산해 테스트에 적습니다.
4. 렌더러 테스트(테스트 시계, `mainClock.autoAdvance = false`): 바탕 `Alpha(0.2)`에 0에서 1로 가는 1000ms `linear`, 지연 200ms, fill 없음을 걸면 100ms에 0.2, 700ms에 0.5, 1300ms에 0.2입니다. fill `Backwards`면 100ms에 0, `Forwards`면 1300ms에 1입니다. 같은 방식으로 `Background`(sRGB 사전곱 중간색), `Color`, `Transform`(`rotate(0)`에서 `rotate(720deg)`, 500ms에 360도가 아니라 정확히 한 바퀴 돈 모양이고, 250ms에 180도)를 확인합니다. 값은 노드의 그리기 결과와 `boundsInRoot`로 읽습니다. `Matrix` 보간과 `linear()` 분할은 꼭짓점 기준 0.01dp 안입니다.
5. 1초짜리 `Alpha`와 `Transform` 애니메이션이 60프레임 도는 동안, 이벤트를 요청하지 않았으면 Host의 `render_frame`과 `dispatch_event`가 한 번도 불리지 않습니다. `Active`와 `End`를 요청했으면 정확히 두 번 불립니다(가짜 Host의 호출 횟수).
6. 무한 반복 `Alternate` 애니메이션에서 `Iteration`이 반복 경계마다 한 번 오고, 프레임 하나가 여러 경계를 넘어도 한 번 옵니다. 반복 3회짜리는 `End`가 정확히 한 번 오고 `elapsed_ms`가 활성 길이와 같습니다. 요청하지 않은 종류는 오지 않습니다.
7. 재생 중에 같은 속성의 바탕값 `SetModifier`가 와도 보이는 값이 바뀌지 않고, fill 없이 끝난 뒤에 새 바탕값이 보입니다. fill `Forwards`면 바탕값이 바뀌어도 끝 값이 남고, `Cancel` 뒤에 새 바탕값이 보입니다.
8. 같은 열쇠로 FromPresented를 켠 `StartAnimation`을 재생 중간에 보내면, 새 애니메이션의 첫 프레임 값이 직전 프레임 값에서 한 프레임 분의 변화 이상 튀지 않습니다.
9. slot 0의 transition과 slot 1의 animation이 겹치면 slot 1이 보이고, slot 1이 fill 없이 끝난 다음 프레임부터 slot 0이 보입니다.
10. `Pause`한 애니메이션은 테스트 시계를 500ms 진행해도 값이 그대로이고, `Resume` 뒤에는 멈춘 시간만큼 늦게 끝납니다. `Remove`한 노드의 애니메이션은 표에서 사라지고 이벤트가 오지 않습니다. 없는 열쇠에 대한 `ControlAnimation`은 아무 일도 하지 않습니다.
11. `Alpha`, `Background`, `Transform`, `Color` 애니메이션이 도는 동안 그 노드의 recomposition 횟수와 측정 횟수가 0입니다(계측 테스트).
12. `Transform` 애니메이션이 도는 동안의 적중 판정이 그 프레임에 보이는 모양을 따릅니다(FR-41.1 수용 기준 5를 애니메이션 중간 시각에서 반복).
13. **CSS transition 하나가 배치 하나입니다.** 속성 하나의 transition을 시작하는 갱신은 `StartAnimation` 하나가 든 배치 하나로 나가고, 재생이 끝날 때까지 그 애니메이션 때문에 나가는 배치는 0입니다. 프레임마다 내는 배치가 없습니다(가짜 Renderer가 받은 배치 수와 레코드 수로 확인).
14. 재생 중에 테마의 명암을 바꾸면 `Paint::Role` 키프레임의 색이 다음 프레임부터 새 테마 값을 향합니다.
15. 애니메이션 100개가 도는 정상 상태에서 렌더러의 프레임당 힙 할당이 0바이트입니다(`BoundaryCostTest`와 같은 방식으로 실측). 모두 끝난 뒤에는 프레임이 더 요청되지 않습니다.
16. 노드 1000개가 동시에 `Transform` 애니메이션을 도는 화면의 프레임 시간이 NFR-9 예산 안이고, 수치를 이 항목에 기록합니다.
17. `ReducedMotionChanged`가 시작 후 한 번 오고, 시스템 설정을 바꾸면 한 번 더 옵니다. 모션 감소가 켜져 있어도 `StartAnimation`은 레코드대로 재생되고, `Motion` 역할은 한 프레임 안에 끝납니다. 시스템 설정 변경은 데스크톱 세 플랫폼에서 수동으로 확인하고 그렇게 적습니다.
18. 상속되는 글자 색(렌더러 테스트, 테스트 시계). `color`가 파랑인 `AbsoluteBox` 안의 `Column`에 든 `Text` 둘 가운데 자기 `color`가 없는 것은 파랑으로, 자기 `color`가 빨강인 것은 빨강으로 그려집니다(`fr41_text_inherits_its_containers_colour`).
19. 컨테이너 하나의 애니메이션이 그 안의 글자를 모두 다시 칠합니다(렌더러 테스트, 테스트 시계). 빨강에서 파랑으로 가는 `Color` 애니메이션 하나를 컨테이너에 걸고 절반에서 멈추면, 그 안에서 자기 색이 없는 `Text`는 깊이와 상관없이(컨테이너 안의 `Column` 안, 그 안의 `Box` 안) 모두 빨강과 파랑의 중간색으로 그려지고, 자기 색이 있는 `Text`는 그 색을 지킵니다. 배치에는 `StartAnimation`이 하나뿐이고 어느 `Text`도 레코드를 받지 않으며, 재생하는 동안 그 `Text`들은 다시 구성되지 않습니다(`fr41_one_animation_on_a_container_recolours_every_text_inside_it`).
20. 테두리 색 애니메이션(렌더러 테스트, 테스트 시계). 너비 8의 `BorderEach`(네 변 빨강)와 너비 8의 `Border`(빨강)에 각각 빨강에서 파랑으로 가는 `BorderColor` 하나를 걸고 절반에서 멈추면, 네 변의 테두리 모두 중간색으로 그려지고 테두리 안쪽은 칠해지지 않습니다(`fr41_an_animated_border_colour_is_what_is_drawn`).

#### FR-41.2.1 3D 변환 노드의 애니메이션 (`Agreed`, dioxus-compose#46, [leader, 2026-11-22])

`Transform3D`(FR-41.3)를 단 노드에는 `Transform` 애니메이션을 걸 수 없습니다. 그 노드에는 `Transform` 수정자가 없으므로 렌더러는 이를 `ProtocolError`로 보고합니다. 3D 변환은 행렬 하나로 접혀 오므로, FR-41.2의 함수 목록 보간은 적용되지 않습니다. 그 노드의 변환은 새 대상 `Transform3D`로 재생합니다.

- **대상**: `AnimatedProperty::Transform3D = 6`. 키프레임의 값은 4×4 행렬, `f32` 열여섯 칸이고 FR-41.3의 `m`과 같은 순서(열 우선)입니다. 키프레임은 88바이트입니다.
- **바탕값**: 그 노드의 첫 `Transform3D` 수정자입니다. 다른 대상과 같이 배치를 다 적용한 뒤에도 없으면 `ProtocolError`이고, 나중에 그 수정자가 사라지면 애니메이션은 조용히 취소됩니다. 재생하는 동안 바뀌는 것은 행렬뿐이고, 원점과 `backface_hidden`은 바탕 수정자의 값입니다. 그래서 머리의 `origin_x`, `origin_y`는 0이어야 하고, 아니면 `ProtocolError`입니다. 원점이 두 곳에 있으면 어느 쪽이 이기는지를 또 정해야 하기 때문입니다.
- **보간**: CSS Transforms Level 2의 3D 행렬 보간입니다. 두 끝 행렬을 이동, 확대, 기울임, 원근, 사원수 회전으로 분해하고, 타이밍을 거친 진행도로 성분마다 보간하며(사원수는 구면 선형 보간), 다시 합칩니다. 어느 한 끝이 분해되지 않으면(특이 행렬) CSS처럼 진행도 0.5에서 한 끝에서 다른 끝으로 건너뜁니다.
- **회전 수**: 행렬은 `rotateY(0)`과 `rotateY(360deg)`를 구분하지 못합니다(FR-41.2가 함수 목록을 보내는 이유). 그래서 Host는 한 구간의 회전이 180도를 넘으면 그 구간을 180도 미만의 구간들로 나눠 키프레임을 더 보냅니다. 나눈 키프레임의 타이밍은 원래 구간의 곡선을 이어 붙인 것이 되도록 Host가 정합니다. 렌더러는 받은 키프레임만 보간합니다.
- **그리기**: 보간한 행렬은 그리기 단계에서 FR-41.3의 레이어 경로로 매 프레임 그립니다. 재생 중에 그 노드는 다시 구성되지도 측정되지도 않고, 적중 판정은 그 프레임의 모양을 따릅니다. `from_presented`는 지금 보이는 행렬에서 시작합니다.
- 와이어 추가분은 열거값 하나와 키프레임 값 하나입니다. 기존 레코드의 바이트는 바뀌지 않고, 스키마 해시는 움직입니다.

수용 기준:

1. `Transform3D` 대상의 `StartAnimation`이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 프로토콜 벡터에 새 레코드로 붙고 기존 레코드는 그대로, `fr41_2_1_transform3d_animation_round_trips`).
2. 다음은 `ProtocolError`이고 프로세스가 중단되지 않습니다: NaN이나 무한대가 든 키프레임 행렬, 0이 아닌 머리의 원점, 배치를 다 적용한 뒤에도 `Transform3D` 수정자가 없는 노드, `Transform3D` 노드의 `Transform` 애니메이션(`fr41_2_1_transform3d_animation_needs_its_base_modifier`).
3. 보간 표 테스트: `rotateY(0)`에서 `rotateY(90deg)`로 가는 구간의 0.5 지점이 `rotateY(45deg)`의 행렬과 칸마다 0.0001 안에서 같습니다. `translate3d`, `scale3d`, `perspective`가 든 두 행렬의 중간값이 CSS Transforms 2의 식으로 계산한 기대값과 같고, 특이 행렬은 0.5에서 건너뜁니다(`fr41_2_1_matrix_interpolation_follows_css_transforms_2`).
4. 렌더러 테스트(테스트 시계): 재생 중간에 노드의 그림과 `boundsInRoot`가 그 순간의 행렬을 따르고, 재생 중 recomposition과 측정 횟수가 0입니다(`fr41_2_1_transform3d_animation_draws_without_recomposition`).
5. Rust 작성 API로 `KeyframeValue::Matrix3D`를 키프레임에 쓸 수 있고, 작성 API 테스트가 그 레코드를 확인합니다(`fr41_compose_api_animates_a_3d_matrix`).
6. dioxus-compose에서 3D 변환을 지나는 CSS transition과 animation이 이 대상으로 나가고, 180도를 넘는 회전은 나뉜 키프레임으로 나갑니다(dioxus-compose FR-34.1, FR-34.2의 테스트).

---

### FR-41.3 3D 변환 (`Agreed`)

`rotateX`, `rotateY`, `perspective`, `matrix3d`처럼 2D 아핀 레코드(FR-41.1)로 나타낼 수 없는 변환입니다. 노드와 그 안의 내용 전부를 4x4 행렬로 그립니다. 레이아웃에는 영향을 주지 않고, 적중 판정은 변환된 모양을 따릅니다. 오너가 2026-10-25에 승인했습니다(이슈 #105).

#### 값

- `Modifier::Transform3D { m: [f32; 16], origin_x, origin_y, backface_hidden }`. 수정자 태그 27.
- `m`은 열 우선(column-major)입니다. CSS `matrix3d(a1, b1, c1, d1, a2, ...)`의 인자 순서와 같고, `m[4 * column + row]`입니다. 열 벡터 기준으로 `p' = M · (x, y, z, 1)`, 화면 좌표는 `(x'/w', y'/w')`입니다. 이동 성분(`m[12]`, `m[13]`, `m[14]`)과 `perspective` 항(`m[11] = -1/d`)은 CSS px와 같은 단위로, Host가 `Offset`과 같은 변환을 합니다.
- `origin_x`, `origin_y`는 FR-41.1과 같은 뜻입니다. 노드가 측정된 크기(border box)에 대한 비율이고 `(0.5, 0.5)`가 가운데입니다. 원점의 z는 0입니다. 길이로 쓴 원점은 Host가 `T(o)·M·T(-o)`로 행렬에 접어 넣고 원점을 `(0, 0)`으로 보냅니다.
- **Host는 CSS의 3D 함수를 모두 행렬 하나로 접습니다.** `rotateX`, `rotateY`, `rotateZ`, `rotate3d`, `translateZ`, `translate3d`, `scaleZ`, `scale3d`, `perspective()`, `matrix3d`와 2D 함수들을 `transform` 속성에 적힌 순서대로 곱합니다. `perspective()`는 곱의 그 자리에서 행렬 안에 들어갑니다. 요소의 `perspective` 속성(부모가 자식에게 주는 원근)은 Host가 자식의 행렬 앞에 `perspective(d)`를 `T(po)·P·T(-po)`로 접어 보냅니다. 그래서 렌더러는 원근을 따로 받지 않습니다.
- `backface_hidden`은 `backface-visibility: hidden`입니다. 레코드 안의 플래그로 보냅니다. 따로 태그를 두지 않는 이유: 이 플래그는 행렬과 함께 바뀌고(회전하는 카드), 별도 수정자로 나누면 같은 노드의 갱신이 레코드 둘이 됩니다(FR-41.1이 두 수정자 안을 버린 이유와 같습니다). 와이어에서는 8바이트 한 칸이고 값은 `0` 또는 `1`입니다. 그 밖의 값은 `ProtocolError`입니다(`Clip`의 플래그와 같습니다).
- **2D만 있는 변환은 이 수정자로 보내지 않습니다.** 3D 성분이 없는 `transform`은 계속 FR-41.1의 `Transform`입니다. 한 노드에는 `Transform`과 `Transform3D` 가운데 하나만 둡니다. 둘이 한 목록에 있으면 바깥 것부터 차례로 곱해지지만 Host는 하나로 합쳐 보냅니다.

#### 와이어: 넓은 `SetModifier`

`SetModifier`의 길이는 `28 + 8k`이고(FR-41.1), 머리 12바이트 뒤에 `f32`가 열여덟 개(행렬 16, 원점 2, 72바이트)와 플래그 한 칸(8바이트)이 오므로 `12 + 72 + 8 = 92`바이트이고 `k = (92 - 28) / 8 = 8`입니다. 예전에 행렬만으로 적은 `k = 6`은 원점과 플래그를 더하면 모자랍니다.

```
SetModifier, Transform3D (92바이트)
offset  0  tag: u16 = 3          offset  2  len: u16 = 92
offset  4  node_id: u32
offset  8  index: u16            offset 10  modifier: u16 = 27
offset 12  m[0..2]   (f32 x 2)   offset 20  m[2..4]
offset 28  m[4..6]               offset 36  m[6..8]
offset 44  m[8..10]              offset 52  m[10..12]
offset 60  m[12..14]             offset 68  m[14..16]
offset 76  origin_x: f32         offset 80  origin_y: f32
offset 84  backface_hidden: u64 (0 또는 1)
```

- 두 `f32`가 `u64` 하나에 들어가는 방식은 `Transform`과 같습니다(첫 값이 하위 32비트). 슬롯은 `First`부터 `Tenth`까지 열 개이고, 행렬이 앞의 여덟 개, 원점이 아홉째, 플래그가 열째입니다.
- 태그가 요구하는 길이와 레코드의 `len`이 다르면 `ProtocolError`입니다.
- 태그 27을 더하면 스키마 해시가 바뀝니다. 핸드셰이크가 낡은 쪽을 거절합니다.

#### Compose 대응

- **납작한 노드는 호모그래피 하나입니다.** 내용이 z = 0 평면에 있으므로 그려지는 것은 행렬 열여섯 개 가운데 `x' = (m0 x + m4 y + m12) / w`, `y' = (m1 x + m5 y + m13) / w`, `w = m3 x + m7 y + m15`에 나오는 아홉 개뿐입니다. 렌더러는 이 호모그래피를 `graphicsLayer`로 정확히 그립니다. 안정 API만 쓰고 근사는 없습니다.
  - 원근이 없으면(`m3 = m7 = 0`) 2D 아핀이고 FR-41.1의 두 겹으로 그립니다.
  - 원근이 있으면 먼저 `graphicsLayer` 한 겹을 찾습니다. 한 겹의 행렬은 이동, `rotationX/Y/Z`, 확대, 원근(`cameraDistance`)으로 정해지고, 행렬의 위쪽 두 행이 서로 직교한다는 조건에서 확대와 카메라 거리가 풀립니다. `perspective(d) rotateY(a)`처럼 CSS에서 온 행렬은 이 한 겹이 되고 `rotationY = a`, 카메라 거리는 `d`로 돌아옵니다(CSS `perspective(d)`는 `cameraDistance = d`를 dp에서 px로 바꾼 값을 72로 나눈 것).
  - 한 겹으로 안 되는 행렬(기울임과 원근의 곱, 원근 안쪽의 이동)은 어댑터 경로입니다. 같은 원근 행을 만드는 `rotationX/Y` 한 겹 뒤에 나머지 2x2 변환을 FR-41.1의 아핀 겹으로 쌓습니다. 겹은 정확히 합성되므로 한 겹과 같은 그림이고, 적중 판정도 겹마다 역행렬을 거쳐 같은 모양을 따릅니다. 세 겹까지 쌓입니다.
  - 이 분해와 Compose 레이어의 속성 적용 순서(`prepareTransformationMatrix`)에 기대는 코드는 어댑터 한 파일에 둡니다(NFR-6). 그 파일은 자신이 읽은 Compose 버전을 상수로 기록하고, 모듈이 의존하는 버전과 다르면 빌드가 아니라 테스트가 실패합니다.
- **`backface_hidden`.** 변환된 노드의 뒷면이 보이면(위 호모그래피에서 원근 항을 뗀 2x2 부분의 행렬식이 음수, 곧 그림의 방향이 뒤집힘) 그 노드와 내용을 그리지 않고 적중 판정에서도 뺍니다. `scaleX(-1)`처럼 거울상이 되는 변환도 뒷면입니다. CSS와 같습니다.
- **행렬식이 0이거나 원점에서 `w`(`m15`)가 0 이하인 노드**는 그리지 않고 적중 판정에서도 빠집니다(FR-41.1의 행렬식 0 규칙과 같습니다).
- 값에 NaN이나 무한대가 있으면 `ProtocolError`입니다(NFR-7).
- **레이아웃은 바뀌지 않고**, 적중 판정은 Compose가 변환된 모양으로 합니다. 순서 규칙(`Offset`, `RequiredSize`, `Transform3D`, `Alpha`, ...)은 FR-41.1과 같고 `Transform3D`는 `Transform` 자리에 놓입니다.
- 분해 결과는 레코드 값에서 유도한 캐시로, `remember`의 키가 레코드 값입니다. 값이 바뀌면 레이어 속성만 갱신되고 그 노드와 자식은 다시 측정되지 않습니다.

수용 기준:
1. `Transform3D` 수정자가 92바이트 `SetModifier`로 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(체크인된 프로토콜 벡터). 기존 수정자 0~26의 벡터는 바이트 하나도 바뀌지 않습니다(`fr41_3_transform3d_round_trips`).
2. 값에 NaN이나 무한대가 든 행렬, 0과 1이 아닌 `backface_hidden`, 길이가 92가 아닌 `Transform3D`는 `ProtocolError` 이벤트가 되고 프로세스가 중단되지 않습니다(`fr41_3_non_finite_is_a_protocol_error`).
3. `perspective(400px) rotateY(45deg)`를 가운데 원점으로 단 100x40dp 상자의 네 꼭짓점이 CSS 계산(동차 좌표 나눗셈)과 1px 안에서 맞습니다. 같은 검사를 `rotateX(60deg)`와 둘의 조합에도 합니다(`fr41_3_rotate_perspective_corners_match_css`).
4. `graphicsLayer`로 분해되지 않는 행렬(기울임과 원근의 곱)은 어댑터 경로로 그려져 기준 3과 같은 오차로 맞고, 분해되는 행렬은 어댑터 경로를 타지 않습니다. 어댑터 파일이 묶인 Compose 버전이 빌드에 쓰인 버전과 같은지 검사합니다(`fr41_3_undecomposable_matrix_uses_the_adapter_path`).
5. 변환된 모양 안의 점을 누르면 `Clicked`가 오고, 원래 사각형 안이지만 변환된 모양 밖인 점을 누르면 오지 않습니다(`fr41_3_hit_test_follows_the_shape`).
6. `backface_hidden`이 켜진 노드를 `rotateY(180deg)`로 돌리면 그려지지 않고 눌러도 `Clicked`가 오지 않으며, 켜지 않은 같은 노드는 그려집니다. `rotateY(90deg)`보다 작은 각에서는 켜져 있어도 그려집니다(`fr41_3_backface_hidden`).
7. 변환 값만 바뀐 갱신은 그 노드의 `SetModifier` 하나만 싣고 그 노드와 자식은 다시 측정되지 않습니다(`fr41_3_update_sends_one_record_and_does_not_remeasure`).

### FR-41.5 `transform-style: preserve-3d` (`Draft`)

`transform-style: preserve-3d`는 자식들이 부모와 같은 3D 공간을 공유하게 합니다. 자식의 깊이가 서로 비교되어 앞뒤가 정해지고(교차하는 면도 깊이로 자릅니다), 부모의 변환이 자식에게 합쳐서 적용됩니다.

배경: FR-41.3은 변환마다 노드 하나를 평면으로 합성합니다. 요청한 쪽은 dioxus-compose FR-34.1이고, 카드 뒤집기와 입방체 같은 예가 `preserve-3d`를 씁니다. Host는 `preserve-3d`를 만나면 개발자 경고를 내고 `flat`처럼 그립니다. 틀린 깊이 정렬보다 경고가 낫기 때문입니다.

안정 Compose로 할 수 없는 이유: `graphicsLayer`는 노드마다 자기만의 오프스크린 레이어로 합성하고, 레이어 안의 `cameraDistance`는 그 레이어 하나의 깊이만 다룹니다. 형제 레이어 사이에는 깊이 버퍼가 없고 그리는 순서(체인과 `zIndex`)가 앞뒤를 정합니다. 그래서 두 면이 서로 파고드는 장면이나 자식이 부모의 3D 변환을 이어받는 장면을 안정 API로 그릴 수 없습니다. 정해야 할 것은 (a) 깊이 정렬을 Host가 면 단위로 풀어 `AbsoluteBox` 순서로 보낼지(교차 면은 못 그림), (b) 렌더러가 깊이를 가진 그리기 경로를 가질지(어댑터 파일의 범위를 넘음)입니다. 어느 쪽이든 오너의 결정이 필요하고, 수용 기준은 그때 적습니다.

### FR-41.4 compose-rust 작성 API (`Agreed`)

FR-39의 compose-rust API가 같은 레코드를 씁니다. Compose의 이름을 따릅니다(PR-7).
- `Modifier.graphics_layer { ... }`: 회전, 크기, 이동, 원점, 투명도를 받아 FR-41.1의 `Transform`과 `Alpha`로 내려갑니다.
- `animate_float_as_state`, `animate_color_as_state`, `animate_offset_as_state` 같은 `animate_*_as_state`: 목표값이 바뀌면 `StartAnimation` 하나를 내고, 재생은 렌더러가 합니다. 반환값은 목표값입니다. 재생 중의 값은 Host가 보지 않습니다(D5).
- 모션 역할(FR-24)이 기본이고, 길이와 곡선을 직접 주는 것은 탈출구라는 관계는 같습니다. `animate_*_as_state`는 길이와 곡선을 주지 않으면 `MotionRole::Standard`로 해석합니다.
- **처음 값에서 시작하는 등장 애니메이션(이슈 #1116, [leader, 2026-12-03]).** `Animated<T>`에 `initial(value: T) -> Self`를 둡니다(`animate_float_as_state(1.0, spec).initial(0.0)`). 처음 값이 없으면 노드가 처음 받은 값이 출발점이고 그 뒤의 변경만 재생되므로, 처음 나타나는 노드를 움직여 들이려면 시작 값으로 한 번 그린 뒤 깃발을 바꿔야 했고 그 사이 시작 값이 멈춰 보였습니다. 와이어는 이미 됩니다: FR-41.2의 `start_time_nanos = 0`은 "이 배치가 처음 그려지는 프레임"이고, 바탕 수정자 확인은 배치를 다 적용한 뒤입니다.
  - 처음 값이 있는 `Animated`가 노드에 **처음** 주어지면, 노드를 만드는 배치에 바탕값으로 목표값을, 그리고 `StartAnimation` 하나를 싣습니다: 키프레임 둘(처음 값, `from_presented` 끔. 목표값), `fill = Backwards`, `start_time_nanos = 0`, 그 `spec`의 길이와 곡선, slot 0. `Backwards`는 지연이 있을 때 지연 동안 처음 값이 보이게 합니다. 끝나면 바탕값인 목표값이 이어서 보이므로 경계에서 튐이 없습니다.
  - 그 뒤의 변경은 지금과 같습니다. 같은 노드가 다시 구성되어도 등장 애니메이션은 다시 나가지 않습니다. 노드가 지워졌다 다시 만들어지면 새 노드이므로 다시 나갑니다.
  - 모션 감소: FR-41.2대로 렌더러는 `StartAnimation`에 모션 감소를 적용하지 않습니다. `MotionRole`로 쓴 `spec`은 지금의 `animate_*_as_state`와 같이 Host가 해석합니다.
  - 대상은 `animated_alpha`, `animated_background`, `animated_offset`입니다. 와이어 변경은 없습니다.
- 수용 기준:
  1. compose-rust API로 쓴 `animate_float_as_state` 투명도 전환이, 같은 값을 직접 보낸 `StartAnimation`과 같은 레코드를 냅니다(`fr41_compose_api_emits_the_same_records`).
  2. 재생하는 동안 Host의 recomposition이 0번입니다(`fr41_compose_api_animation_does_not_recompose`).
  3. 처음 값 0, 목표 1인 `animated_alpha`로 노드를 만들면, 만드는 배치에 바탕 `Alpha(1)`과 `StartAnimation` 하나가 들고, 키프레임이 0과 1, `fill = Backwards`, `start_time_nanos = 0`입니다(`fr41_compose_api_initial_value_starts_in_the_creating_batch`).
  4. 렌더러 테스트(테스트 시계): 그 노드가 처음 그려지는 프레임의 알파가 0이고, 길이의 절반에서 곡선의 값, 끝난 뒤 1입니다. 1이 먼저 보이는 프레임이 없습니다(`fr41_initial_value_plays_from_the_first_frame`).
  5. 같은 노드를 다시 구성해도 레코드가 더 나가지 않고, 목표를 바꾸면 지금처럼 `from_presented` 전환 하나가 나갑니다(`fr41_initial_value_applies_only_when_the_node_is_created`).
  6. 처음 값이 없는 `Animated`는 지금과 같은 바이트를 냅니다(`fr41_without_an_initial_value_nothing_changes`).

#### 반복하는 키프레임 애니메이션 (리더 승인 2026-11-30)

`animated_alpha`, `animated_background`, `animated_offset`은 목표값이 바뀔 때 전환 하나를 재생합니다. 숨쉬기, 깜박임, 손 흔들기처럼 계속 되풀이하는 움직임은 FR-41.2의 `StartAnimation`이 이미 재생할 수 있지만(`iterations`의 +inf, `direction`, 키프레임마다의 곡선), Rust에는 노드 번호가 필요한 `start_animation(Animation)`뿐이고 `ui` 코드는 노드 번호를 보지 못합니다. 그래서 `ui`에 작성 API를 둡니다. 와이어는 그대로입니다.

- `Modifier.keyframes(KeyframeAnimation)`를 모든 `ui` 노드에 붙입니다. Compose의 대응은 `rememberInfiniteTransition`과 `infiniteRepeatable`이고, CSS의 대응은 `@keyframes`와 `animation: name 2.4s infinite alternate`입니다. 키프레임은 FR-41.2의 다른 애니메이션처럼 Renderer가 재생하고, 재생하는 동안 Host는 recomposition하지 않습니다.
- 값은 `KeyframeAnimation::alpha([(offset, value), ..])`, `::scale(..)`, `::rotation(..)`(도), `::translation(..)`(dp), `::transform(..)`(키프레임마다 `GraphicsLayer` 하나), `::background(..)`(`Paint`)로 만듭니다. 그 뒤 `.duration_ms(f32)`, `.delay_ms(f32)`, `.repeat(Repeat::Forever | Repeat::Times(f32))`(기본 `Forever`), `.direction(PlaybackDirection)`(기본 `Normal`), `.timing(Timing)`(모든 구간에 적용합니다. 키프레임마다의 곡선은 키프레임에 둡니다), `.origin(x, y)`(`Transform`만, 기본 0.5, 0.5)를 붙입니다. offset은 0에서 시작해 1에서 끝나고 줄어들지 않습니다.
- 한 노드가 여러 개를 가질 수 있습니다(예: 크기로 숨쉬기, 투명도로 깜박임). 각각 자기 속성의 slot을 하나씩 가집니다.
- 수명: 그 수정자를 가진 노드가 처음 구성되는 batch에서 `StartAnimation` 하나가 나가고, `KeyframeAnimation` 값이 바뀔 때만 다시 나가 처음부터 재생합니다. 수정자를 떼거나 노드가 트리를 떠나면 `ControlAnimation(Cancel)`이 나갑니다. 재생하는 동안 경계를 건너는 것은 없습니다.
- 모션 감소: FR-41.2의 렌더러는 `StartAnimation`을 기록된 대로 재생하고 감소는 Host에 맡깁니다. 여기서는 Host가 정합니다. `use_reduced_motion()`이 켜져 있는 동안 이 수정자는 아무것도 시작하지 않고, 노드는 첫 키프레임(offset 0, 목록의 첫 항목)의 값을 보입니다. `direction`이 무엇이든 같고, 노드에 같은 종류의 값(`alpha`, `background`, `graphics_layer`)이 있어도 그 위에 이 값을 그립니다. 그래서 멈춘 모습은 작성자가 고릅니다: 움직임이 없을 때 보일 자세를 offset 0의 키프레임으로 둡니다(예: 레이더 스윕은 0도, 맥박 고리는 크기 1과 투명도 1). 같은 종류의 애니메이션이 여럿이면 나중에 붙인 것의 첫 키프레임입니다. 꺼지면 애니메이션이 시작합니다.
- 와이어 변경도 스키마 변경도 없습니다. Host가 `StartAnimation`과 `ControlAnimation`으로 옮기는 일입니다.
- 포크: 해당 없음.
- 수용 기준:
  1. 숨쉬기 애니메이션(크기 1 → 1.05 → 1, 2400 ms, `Forever`)이 `StartAnimation`을 정확히 하나 내고, 그 바이트가 손으로 만든 레코드와 같습니다(`fr41_4_keyframes_emit_one_start_record`).
  2. 그 뒤 10초 동안의 프레임에서 Host는 batch를 보내지 않고 recomposition이 0번입니다(`fr41_4_keyframes_play_without_batches`).
  3. 수정자를 떼면 Cancel 하나가 나갑니다(`fr41_4_removing_keyframes_cancels`).
  4. 모션 감소가 켜져 있으면 아무것도 시작하지 않고 첫 키프레임의 값이 그려집니다. 끄면 시작합니다(`fr41_4_keyframes_respect_reduced_motion`).
  5. 렌더러: 무한 반복하는 `Alternate` 투명도 애니메이션이 100번 반복한 뒤에도 재생 중입니다(`fr41_4_keyframes_repeat_forever`).

#### 비용

- **와이어.** 수정자 태그 하나(26)와 넓은 `SetModifier` 규칙(Transform 44바이트, 기존 수정자는 28바이트 그대로). Mutation 태그 둘(18, 19), 이벤트 태그 둘(31, 32). 스키마 해시가 바뀝니다. 경계 진입점(PR-2)은 늘지 않습니다.
- **레코드 크기.** 2키프레임 기준으로 `Alpha` 108바이트, `Color`/`Background` 116바이트, 함수 하나짜리 `Transform` 164바이트(머리 52 + 키프레임 둘). 애니메이션이 시작할 때 한 번 나갑니다. 매 프레임 `SetModifier`를 보내는 길(가)이었다면 `Alpha` 하나에 60프레임 동안 28바이트 × 60 = 1680바이트(`Transform`이면 44바이트 × 60)와 Host 스타일 계산 60번이었습니다.
- **코드젠.** 지금 코드젠은 고정 레이아웃 레코드만 생성합니다. 키프레임 배열과 그 안의 변환 함수 배열(반복 그룹)을 생성하는 일이 새로 생깁니다. 경계 코드는 손으로 쓰지 않는다는 제약 때문에 이 비용은 피할 수 없습니다. 넓은 수정자 슬롯도 코드젠에 들어갑니다.
- **렌더러.** 두 겹 레이어 분해(한 파일), 애니메이션 표, Web Animations 시간 모델 함수, `steps()`, 색 공간 둘의 보간, 변환 함수 보간과 2D 행렬 분해, 이벤트 보내기, 모션 감소 설정 읽기(플랫폼 일곱). `Background`와 `Text` 색을 그리기 단계에서 읽도록 바꾸는 일.
- **Host.** compose-rust 쪽은 레코드를 쓰는 함수(`start_animation`, `control_animation`)와 `use_reduced_motion()`뿐입니다. CSS를 레코드로 옮기는 일(목록 맞추기, 원점 접기, 되돌림 단축, `linear()` 분할)은 dioxus-compose의 몫입니다.
- **디자인 시스템.** 늘지 않습니다.

#### 열린 질문 (기술, 설계자들이 정합니다)

1. **글 안의 스팬 색.** `<span>`의 `color` transition은 `Text` 안의 스팬(FR-26) 색이라 `(node, property, slot)`으로 가리킬 수 없습니다. 열쇠에 스팬 번호를 더하는 안(`Color` 대상만, 4바이트)이 있습니다. 블록 요소의 `color`는 Host가 자손 `Text` 노드마다 하나씩 보내면 되지만, 노드가 많으면 레코드가 그만큼 늡니다.
2. **`animation-composition: add`/`accumulate`.** slot은 `replace`만 나타냅니다. 필요하면 머리의 예약 바이트에 합성 방식을 넣을 수 있습니다.
3. **변환이 스크롤 영역에 주는 영향.** CSS는 변환된 상자의 경계를 스크롤 가능한 넘침 영역에 넣지만, Compose의 스크롤은 레이아웃 크기만 봅니다. Host(blitz)가 넘침 영역을 알므로 스크롤 내용의 크기를 그만큼 잡아 보내는 안이 있습니다. dioxus-compose 쪽 결정입니다.
4. **터치 대상 확장.** Compose는 48dp보다 작은 노드의 터치 적중 영역을 넓힙니다(`minimumTouchTargetSize`). CSS에는 없는 동작이라 터치 입력에서는 Chromium과 판정이 다를 수 있습니다. 수용 기준 5는 마우스로 잽니다.
5. **번호.** Mutation 18, 19, 이벤트 31, 32는 FR-38(CodeEditor)이 17과 26~30을 가져간 뒤의 다음 빈 번호입니다(2026-10-03 다시 매김). 수정자 26은 HTML/CSS 원소 초안의 19~25 다음 번호입니다. 다른 초안이 먼저 가져가면 설계자가 다시 매깁니다.

### FR-42 HTML/CSS 화면을 그리는 원소 (`Agreed`, 진행 중, 이슈 #104, PR #74)

> **현황(2026-10-25).** develop에 있습니다. 스키마, 코덱, 프로토콜 벡터, 인터프리터 분기는 PR #74(5ffe1144)로, 그리기와 후속 작업은 PR #83(eeca879a)으로 들어왔습니다. 수용 기준이 모두 증명된 것은 아니므로 상태는 그대로 둡니다.

요청한 쪽: dioxus-compose FR-34(M12, 10-15). Host(`blitz-dom`)가 계산한 상자와 텍스트를 Compose로 그리려면, 계산된 결과를 그대로 놓을 수 있는 원소가 필요합니다. M10 측정(dioxus-compose PR #28)에서 상자 배치는 Chromium과 정확히 같았고 텍스트 폭은 허용치를 넘었습니다. 그래서 **상자는 Host가 계산한 자리에 놓고, 텍스트의 크기는 Compose가 잽니다**(PR-2.1). 소유자 승인 2026-10-03.

번호: `AbsoluteBox` 위젯 44, 수정자 `Offset` 19, `RequiredSize` 20, `BorderEach` 21, `CornerEach` 22, `Shadow` 23, `Clip` 24, `Alpha` 25. CSS 변환은 FR-41이 다룹니다.

#### 42.1 원칙: 새 위젯보다 새 수정자

dioxus-compose의 결정(HTML 경로의 원소 조건) 가운데 하나가 "기존 원소로 표현할 수 있는 것은 새로 만들지 않는다"입니다. CSS 상자는 대부분 지금 있는 `Box`, `Text`, `Image`, `ScrollColumn`/`ScrollRow`에 수정자를 붙인 것입니다. 이 초안이 더하는 것은 수정자가 대부분이고, 위젯은 하나입니다.

#### 42.2 새 위젯: `AbsoluteBox` (태그 44)

- 자식들을 각자의 `Offset` 자리에 놓는 컨테이너입니다. Compose의 `Box`에 자식마다 `Modifier.offset`을 준 것과 같고, 자식끼리 서로의 자리에 영향을 주지 않습니다.
- `blitz-dom`이 이미 모든 상자의 자리를 계산했으므로, Compose가 다시 배치 규칙을 적용하면 안 됩니다. `Column`/`Row`/`Box`는 각자의 배치 규칙이 있어서 이 용도에 맞지 않습니다.
- 자식의 그리는 순서는 자식 순서입니다(뒤의 자식이 위). CSS의 `z-index`와 쌓임 맥락은 Host가 자식 순서로 풀어서 보냅니다.
- 이름은 Compose에 같은 개념의 안정 API 이름이 없어서 개념 이름을 씁니다. 다른 이름(`Layout`, `Canvas`의 변형)은 이미 다른 뜻이 있습니다.

#### 42.3 새 수정자

| 수정자 | 값 | Compose 대응 | CSS |
|---|---|---|---|
| `Offset` | x, y (dp, 부모 기준) | `Modifier.offset` | 계산된 상자 위치 |
| `RequiredSize` | w, h (dp) | `Modifier.requiredSize` | 계산된 상자 크기. 부모 제약을 무시합니다 |
| `BorderEach` | 변마다 두께와 `Paint` | 테두리 네 개를 그리는 그리기 수정자 | `border-top` 등이 서로 다를 때 |
| `CornerEach` | 모서리마다 반지름 (dp) | `RoundedCornerShape(a, b, c, d)` | `border-radius` 네 값 |
| `Shadow` | x, y, blur, spread (dp), `Paint` | 그림자 그리기 수정자 | `box-shadow` 하나. 여럿이면 수정자를 여러 개 |
| `Clip` | 켜짐/꺼짐 | `Modifier.clip(shape)` | `overflow: hidden`. 같은 노드에 `CornerEach`가 있으면 그 둥근 모양으로 자르고, 없으면 사각형으로 자릅니다. CSS도 `border-radius`가 있는 상자의 `overflow: hidden`은 둥근 모양으로 자릅니다 |
| `MatchParentSize` | 값 없음, 태그 31 | `Box` 계열 부모의 크기를 늘리지 않고 부모의 경계에 맞춥니다. `Box` 계열의 자식에서만 사용합니다 |
| `Alpha` | 0..1 | `Modifier.alpha`(`graphicsLayer`) | `opacity`. 자식까지 한 묶음으로 합성한 뒤 한 번 적용합니다. 자식마다 따로 적용하지 않습니다. CSS `opacity`도 같은 방식입니다 |
| `BackgroundBrush` | 사각형(x, y, w, h, dp, 노드 기준), `Paint`, 타일 방식(`NoRepeat=1`, `Repeat=2`, `RepeatX=3`, `RepeatY=4`), 타일 크기(w, h, dp) | 위치와 크기를 가진 브러시를 그리는 그리기 수정자 | `background-position`, `background-size`, `background-repeat`. 수정자 태그 28 |

- `BackgroundBrush`(소유자 승인 2026-10-25, 이슈 #95)는 수정자 태그 28입니다. 27은 FR-41.3의 `Transform3D`가 가집니다. 지금은 겹마다 잘린 상자를 두고 타일마다 `Box`를 하나씩 만들어(겹당 1024개까지) 노드가 늘어납니다. 이 수정자는 노드 하나에서 브러시를 노드 안의 사각형에 놓고, 타일 방식대로 되풀이합니다. 겹이 여럿이면 Host가 CSS의 겹 순서를 풀어 수정자를 여러 개 보냅니다. 값은 `Shadow`처럼 16바이트 칸에 들어가지 않으므로 FR-41.1의 가변 길이 `SetModifier` 규칙을 따르고, `k`는 스키마가 정합니다. 타일 방식과 타일 크기가 어긋난 값(w나 h가 0 이하, 모르는 방식)은 `ProtocolError`입니다.
- 기존 `Border`, `Shape`, `Elevation`은 그대로 둡니다. 네 변이 같으면 Host가 기존 `Border`를 씁니다.
- **그림자는 노드의 모양을 따릅니다.** `Shadow`의 윤곽은 그 노드의 `CornerEach`, 없으면 `Shape` 또는 `ShapeRole`, 없으면 사각형입니다. 둥근 카드에 사각 그림자가 깔리면 모서리 밖으로 그림자 귀퉁이가 보이고, 그것은 CSS `box-shadow`가 `border-radius`를 따르는 것과 다릅니다.
- **그림자 목록.** 그림자 여럿은 `Shadow` 수정자 여럿이고(위 표), 나열한 순서대로 아래에서 위로 그립니다. Ember의 목업처럼 가깝고 진한 그림자 하나와 멀고 옅은 그림자 하나를 겹치는 카드, 입력창, 떠 있는 바, 팝오버가 이것을 씁니다. dioxus-compose는 `Column`, `Row`, `Box`, `Card`에 `shadow` 목록 속성을 두어 CSS 순서(첫 항목이 맨 위)대로 받아 이 수정자들로 보냅니다. 와이어는 그대로입니다.
- 위 두 항목은 소유자 승인입니다(2026-10-26, 질문 "그림자가 요소의 둥근 모서리를 따르는 것과, Column/Row/Box/Card의 그림자 목록 속성을 FR-42.3 개정으로 SPEC에 넣는 것을 승인하시나요?"에 "승인", 기록 #299). 같은 승인으로 목업 맞추기 범위의 디자인 툴킷 SPEC 보강은 리더가 판단합니다.
- **와이어 길이.** `Shadow`(값 24바이트)와 `BorderEach`(48바이트)는 지금의 16바이트 수정자 칸에 들어가지 않습니다. FR-41.1이 정한 가변 길이 `SetModifier` 규칙(`28 + 8k`바이트, `k`는 수정자 태그마다 스키마에 고정)을 따라 `Shadow`는 `k = 1`, `BorderEach`는 `k = 4`입니다. 나머지 다섯은 `k = 0`이라 지금 레코드와 같습니다.
- 색은 `Paint`입니다. CSS 색은 리터럴이므로 `Paint::Literal`이 쓰입니다. 테마 변수(`--vscode-*`)를 색 역할로 옮기는 것은 dioxus-compose의 변환기 몫이고, 옮길 수 있는 것만 `Paint::Role`이 됩니다.
- `overflow: scroll`/`auto`는 새 수정자가 아니라 기존 `ScrollColumn`/`ScrollRow`(둘 다면 둘을 겹침)로 놓습니다. 스크롤 위치는 렌더러가 소유합니다(D5).
- 이미지(`<img>`, `background-image`)는 기존 `Image`와 브러시 에셋(FR-23)입니다.

#### 42.4 텍스트

- 텍스트 조각은 기존 `Text`(FR-26 스팬 포함)이고, `Offset`과 너비를 받습니다. 줄바꿈과 글자 위치는 Compose가 정합니다.
- 레이아웃 도중 텍스트 크기는 PR-2.1 측정 호출로 렌더러에 묻습니다(소유자 승인 2026-10-03). HTML 텍스트의 글자 모양 속성(글꼴 이름, `word-break`, `tab-size` 등)은 FR-40입니다. 그래서 측정과 그리기가 같은 글꼴 해석을 씁니다.

#### 42.5 갱신 비용

- 상자 하나의 배경색이 바뀌면 그 노드의 `Background` 수정자 한 건만 나갑니다(dioxus-compose FR-34 기준 4).
- 창 크기가 바뀌어 많은 상자의 자리가 바뀌면, 바뀐 상자마다 `Offset`/`RequiredSize` 한 건씩입니다. 수천 개의 상자가 한 번에 움직이는 경우의 프레임 시간은 NFR-9 예산으로 측정해 기록합니다.

#### 수용 기준

1. `AbsoluteBox` 안의 자식이 `Offset` 자리에 정확히 놓이고(오차 0dp), 서로의 크기에 영향을 주지 않습니다.
2. 새 수정자 일곱 가지가 각자 Compose 대응대로 그려지고, 데스크톱 렌더러에서 스크린숏 테스트로 확인됩니다.
3. 네 변이 같은 테두리와 하나의 반지름은 기존 수정자로 나가고, 새 수정자는 값이 서로 다를 때만 나갑니다.
4. 수정자 하나만 바뀐 갱신에서 그 노드의 그 수정자 말고는 아무것도 나가지 않습니다.
5. `BackgroundBrush`가 지정한 사각형에 브러시를 놓고 `NoRepeat`, `Repeat`, `RepeatX`, `RepeatY`대로 되풀이합니다. 타일이 수천 개여도 노드는 늘지 않습니다(fr42_background_brush_tiles_without_extra_nodes).
6. 이 원소들로 dioxus-compose FR-34 수용 기준 1의 세 구역 중 상자(텍스트 제외)가 그 상자 허용치를 지킵니다.
7. 둥근 노드(`CornerEach`, `Shape`, `ShapeRole`)의 그림자가 같은 모서리 반경으로 그려지고 모서리 밖에 사각 귀퉁이가 없습니다.
8. `Shadow` 셋을 단 노드가 세 겹을 나열 순서대로 그립니다.

#### 비용

위젯 태그 하나(44), 수정자 일곱. 렌더러의 그리기 코드(테두리 네 변, 그림자). 디자인 시스템 규칙은 늘지 않습니다. CSS가 모양을 정하므로 디자인 시스템이 개입하지 않는 것이 이 원소들의 성격입니다.

열린 질문: `AbsoluteBox`라는 이름. 더 나은 개념 이름이 있으면 바꿉니다.

### FR-43 확대 배율: OS 글자 크기와 앱 확대 (`Agreed`, 진행 중, 이슈 #68, PR #77)

> **현황(2026-10-25).** develop의 데스크톱 렌더러는 `fontScale`을 1로 고정하고 OS 글자 크기를 읽지 않습니다(#68). 창 코드는 포크가 가지므로(FR-19.8) OS 글자 크기 읽기는 포크의 PR #156에 있고, 앱 확대 수준, `ZoomChanged`, `IslandZoom`은 이 저장소의 PR #267에 있습니다. 둘 다 병합되지 않았습니다. 이전 판이 적은 "PR #77이 OS 글자 크기를 읽는다"는 맞지 않습니다.

소유자 결정(2026-10-03): "vscode 기준". VS Code의 `window.zoomLevel`처럼 화면 전체를 확대하고, 시작값은 OS 글자 크기입니다. 검토 문서(HTML 화면의 접근성 배율)의 (e)안입니다.

- **배율.** `k = os × app`입니다.
  - `os`는 OS의 글자 크기 배율입니다(Windows `UISettings.TextScaleFactor`, GNOME `text-scaling-factor`, KDE 글꼴 DPI, iOS Dynamic Type, Android `fontScale`. macOS는 공개 설정이 없어 1입니다).
  - `app`은 앱 확대 수준 `level`에서 `1.2^level`입니다. VS Code와 같은 단계입니다. `level`은 정수이고 -8에서 8까지입니다.
- **조절 경로.** Renderer가 키를 받습니다. macOS는 `⌘+`, `⌘-`, `⌘0`, Windows와 Linux는 `Ctrl++`, `Ctrl+-`, `Ctrl+0`입니다. 앱이 `on_key`에서 그 키를 소비하면(FR-12) 확대하지 않습니다. Host가 수준을 정하는 길도 있습니다. 창 노드의 `ZoomLevel` 속성(정수)이고, 메뉴의 "확대" 항목이 이것을 씁니다.
- **저장.** 앱 확대 수준은 UI 로컬 상태라 Renderer가 저장합니다(D5). 앱 식별자마다 하나이고, 위치는 플랫폼의 설정 저장소입니다(macOS `NSUserDefaults`, Windows `%APPDATA%\<앱>\`, Linux `$XDG_CONFIG_HOME/<앱>/`, iOS와 Android는 앱의 기본 설정, Web은 `localStorage`). 다음 실행에서 그대로 시작합니다.
- **적용.**
  - HTML 영역(FR-42의 `AbsoluteBox` 하위 트리)은 `Density(density × k, fontScale = 1)` 안에서 그립니다. 영역의 `k`는 영역 뿌리 `AbsoluteBox`의 속성 `IslandZoom`(f32)으로 Host가 보냅니다. Host는 `ZoomChanged`로 받은 `k`를 그대로 쓰거나, 영역마다 다른 값을 줄 수 있습니다. `absolute_size` 텍스트는 이 `Density`로 재고 그립니다. Host는 CSS 뷰포트를 창 크기 ÷ `k`로 잡고 배치합니다. 포인터 좌표는 영역 기준 CSS px로 옵니다.
  - 네이티브 위젯은 `Density(density × app, fontScale = os)`입니다. 같은 `k`에서 HTML 글자와 네이티브 글자의 크기가 같습니다.
  - 측정 호출(PR-2.1)은 요청의 `zoom` 칸으로 같은 배율을 씁니다.
- **Host에 알리기.** 이벤트 `ZoomChanged`(이벤트 태그 33)가 `k`, `os`, `level`을 싣고, 시작할 때 한 번, 그 뒤 값이 바뀔 때마다 옵니다. Host는 받으면 측정 캐시를 비우고 다시 배치합니다. 화면을 다른 모니터로 옮겨 `density`만 바뀌는 것은 `k`를 바꾸지 않으므로 이 이벤트가 오지 않습니다.

수용 기준:
1. OS 글자 크기를 바꾸면 재시작 없이 `ZoomChanged`가 한 번 오고, HTML 영역과 네이티브 위젯의 글자가 같은 비율로 커집니다(fr43_os_text_size_reaches_both_worlds).
2. `⌘+`를 두 번 누르면 `level = 2`, `k = os × 1.44`가 되고, 다시 실행해도 `level = 2`로 시작합니다(fr43_app_zoom_steps_and_persists).
3. 앱이 소비한 `⌘+`는 확대하지 않습니다(fr43_consumed_zoom_key_does_not_zoom).
4. `k = 1.25, 1.5, 2`에서 측정 호출의 값과 그린 크기가 같습니다(fr43_measure_follows_zoom).
5. `k`가 바뀌어도 `absolute_size` 텍스트의 `fontScale`은 1이고, 크기는 `k`로만 바뀝니다(fr43_absolute_size_ignores_font_scale).
6. 다섯 플랫폼과 Web에서 기준 1과 2가 통과합니다. macOS는 기준 2만 해당합니다.

#### 43.1 창 밀도가 바뀌었다는 이벤트 `DensityChanged` (소유자 승인 2026-10-25)

Host는 디스플레이 배율(밀도)을 모르고 바뀐 것도 모릅니다. 위의 `ZoomChanged`는 밀도만 바뀌는 이동에는 오지 않습니다. 측정 호출은 Renderer가 `Density(density × k)`로 재므로 측정값은 밀도를 이미 따르지만, HTML 레이아웃은 CSS의 `window.devicePixelRatio`와 `@media (resolution)`, `image-set()`과 `srcset`으로 고를 이미지의 해상도, 1 CSS px 헤어라인 테두리를 장치 픽셀에 맞추는 일에 밀도 값이 필요합니다. CSS px에서 dp로의 배치 자체는 1 CSS px = 1 dp에 `k`를 곱하는 것이라 밀도가 필요 없습니다.

- 새 이벤트 `DensityChanged`, 이벤트 태그 53. 노드가 아니라 Host에게 오며 `node_id = 0`, `handler_id = 0`입니다(`ColorSchemeChanged`, `ReducedMotionChanged`와 같은 종류).
- 페이로드는 `scale: f32`(장치 픽셀 ÷ dp, 예: 2.0)이고, 레코드는 20바이트(머리 16, `scale@16`)입니다. 0 이하나 NaN은 `ProtocolError`입니다.
- 시작할 때 첫 프레임 전에 한 번, 그 뒤 값이 바뀔 때(모니터 이동, OS 배율 변경)마다 옵니다. 같은 값이 연달아 오지 않습니다. 오기 전에 Host가 읽는 값은 1.0입니다.
- `ZoomChanged`와 독립입니다. `WindowSizeChanged`나 `ZoomChanged`에 칸을 더하지 않습니다. 속성 블록도 쓰지 않습니다(Host에서 Renderer로 가는 값이 아닙니다).
- 번호는 FR-53의 창 이벤트(39-47), FR-45(48, 49), `FileDialogResult`(50), FR-38의 `CodeEditGroupResult`(51), FR-44(52) 다음입니다. 처음에는 42였으나 FR-53의 `WindowDrag`와 겹쳐 53으로 옮겼습니다(2026-11-13, 리더 잠정 승인, 이 번호로 보낸 적은 없습니다). `EventPayloadType`이 하나 늘고 스키마 해시가 바뀌며 `events.bin` 프로토콜 벡터에 항목이 하나 더해집니다. 창 코드는 포크 소관이므로(FR-19.8) 이 저장소는 값을 읽어 내보내는 호출만 가집니다.

수용 기준:
1. 레코드가 20바이트이고 프로토콜 벡터와 일치합니다(fr43_density_event_round_trips).
2. 첫 이벤트가 오기 전 읽는 값은 1.0입니다(fr43_density_defaults_to_one_before_the_first_event).
3. 값이 바뀌면 읽는 쪽이 깨어나고, 같은 값은 깨우지 않습니다. 가짜 렌더러가 `DensityChanged(2.0)`를 보내면 측정 캐시가 비워집니다(fr43_density_change_reaches_readers).
4. 시작할 때 현재 밀도가 한 번 보고됩니다(fr43_density_reported_at_start).
5. 창을 다른 배율의 모니터로 옮기면 새 밀도가 한 번 보고됩니다(fr43_density_reported_when_window_changes_screen). 모니터를 옮기는 확인이라 수동입니다.
6. 다섯 플랫폼과 Web에서 기준 4가 통과합니다.

### FR-44 시스템 색 구성표가 바뀌었다는 이벤트 (`Agreed`, 소유자 승인 2026-10-25, 이슈 #97)

`Theme`의 `color_scheme`이 `FollowSystem`이어도 Host는 시스템의 밝음과 어두움이 바뀐 것을 알 수 없습니다. HTML 경로는 `prefers-color-scheme` 미디어 쿼리를 다시 풀고 다시 배치해야 하므로 이 사실이 필요합니다. dioxus-compose의 HTML 다리(`feat/html-compose-bridge`)를 쓰다가 드러났습니다.

- 새 이벤트 `ColorSchemeChanged`, 이벤트 태그 52(처음에는 41이었으나 FR-53의 `WindowMoved`와 겹쳐 옮겼습니다. 2026-11-13, 리더 잠정 승인, 이 번호로 보낸 적은 없습니다). `ReducedMotionChanged`(FR-41.2)와 `DesignSystemResolved`(FR-32)처럼 노드가 아니라 Host에게 오며, `node_id = 0`, `handler_id = 0`입니다.
- 페이로드는 `scheme: u32`(0 밝음, 1 어두움)이고, 레코드는 20바이트(머리 16, `scheme@16`)입니다. 모르는 값은 `ProtocolError`입니다.
- 시작할 때 첫 프레임 전에 한 번, 그 뒤 시스템 값이 바뀔 때마다 옵니다. 같은 값이 연달아 오지 않습니다.
- 스키마 해시가 바뀌고 `EventPayloadType`이 하나 늘며 프로토콜 벡터에 항목이 하나 더해집니다.

수용 기준:
1. OS의 밝음/어두움을 바꾸면 재시작 없이 `ColorSchemeChanged`가 한 번 옵니다(fr44_system_scheme_change_reaches_the_host).
2. 시작할 때 현재 값이 한 번 오고, 같은 값은 다시 오지 않습니다(fr44_scheme_is_reported_at_start_and_never_repeated).
3. 레코드가 20바이트이고 프로토콜 벡터와 일치합니다(fr44_color_scheme_event_round_trips).
4. 다섯 플랫폼과 Web에서 기준 1이 통과합니다. OS 설정을 바꾸는 확인이라 수동입니다.

### FR-45 노드마다 포커스를 얻은 사건과 키를 뗀 사건 (`Agreed`, 소유자 승인 2026-10-25, 이슈 #98)

지금 노드 이벤트에는 `OnFocusLost`(8)와 `OnKeyDown`(9)만 있습니다. DOM의 `onfocus`, `onfocusin`, `onkeyup`은 대응하는 원천 사건이 없어 HTML 경로에서 결코 일어나지 않습니다. dioxus-compose의 HTML 다리를 쓰다가 드러났습니다.

- 새 노드 이벤트 `OnFocusGained`. 그 노드나 그 하위가 포커스를 얻을 때 옵니다. 페이로드는 없습니다.
- 새 노드 이벤트 `OnKeyUp`. FR-12.1의 `KeyDown`과 같은 페이로드(`code`, `text`, 수정자, `repeat`)를 싣고, 키를 뗄 때 옵니다.
- 둘 다 핸들러가 등록된 노드에만 보냅니다. 등록이 없으면 경계를 건너지 않습니다.
- 번호. 핸들러 속성은 `OnFocusGained` 117, `OnKeyUp` 118입니다(15.2.2의 규칙대로 FR-40의 110-116 뒤입니다). 이벤트 태그는 FocusGained 48, KeyUp 49입니다. 33은 FR-43의 `ZoomChanged`가, 34-38은 FR-38.9가, 39-47은 FR-53의 창 이벤트가 가집니다.
- 스키마 해시가 바뀝니다.

수용 기준:
1. 포커스를 받은 `TextField`가 `OnFocusGained`를 한 번 보내고, 포커스를 잃으면 `OnFocusLost`를 보냅니다(fr45_focus_gained_and_lost_pair).
2. 키 하나를 눌렀다 떼면 `OnKeyDown` 다음에 같은 `code`의 `OnKeyUp`이 옵니다(fr45_key_up_follows_key_down).
3. 핸들러가 없는 노드에는 두 이벤트 모두 경계를 건너지 않습니다(fr45_unregistered_nodes_get_no_events).

### FR-46 노드 단위 포인터 이벤트 (`Agreed`, dioxus-compose 소유자 결정 D8, 이슈 #116, 개정 이슈 #1116 [leader, 2026-12-03])

요청한 쪽: dioxus-compose FR-34.5 수용 기준 1(포인터 이동, hover, `:hover`/`:active`)과 2(`mousedown`/`mouseup`, `dblclick`, `contextmenu`, `wheel`, 드래그, 포인터 캡처). dioxus-compose의 고정 rev에는 포인터 이벤트가 없고, FR-18.1이 8-15를 제스처용으로 예약만 해 두었습니다. HTML 경로는 `blitz-dom`이 만든 표시 목록을 Host가 직접 적중 판정하므로(FR-42), Renderer에 필요한 것은 "어느 HTML 상자인가"가 아니라 "구독한 노드 안에서 포인터가 어떻게 움직였는가"입니다. 그래서 위젯마다 제스처를 나누는 대신 **이벤트 하나에 종류 칸을 둡니다.**

#### 46.1 구독

- 이벤트를 받는 노드는 구독한 노드뿐입니다. 구독은 노드마다의 선택 사항이고 속성 둘로 합니다. 핸들러 `OnPointer`(속성 태그 67, 값은 핸들러 id)와 받을 종류의 비트마스크 `PointerKinds`(속성 태그 140, `u32`, 종류 `k`의 비트는 `1 << (k - 1)`)입니다.
- 둘 중 하나라도 없거나 마스크가 0이면 구독이 아닙니다. **구독하지 않은 노드에는 포인터 입력 수정자를 붙이지 않습니다**(FR-18.1과 같은 규칙, NFR-9). 마스크에 `Move`가 없으면 이동을 위한 호버 추적도 켜지 않습니다.
- Renderer는 포인터 아래에서 해당 종류를 구독한 가장 깊은 노드에 먼저 보냅니다. 핸들러가 소비하지 않으면(46.5) 같은 종류를 구독한 가장 가까운 조상으로 올라갑니다. `Enter`와 `Leave`는 올라가지 않고 노드마다 따로 옵니다(DOM의 `pointerenter`, `pointerleave`와 같습니다).
- 18.1.1이 예약한 67번(`OnPointerEnter`)을 `OnPointer`가 씁니다. 아직 전송된 적이 없어 움직이는 바이트가 없습니다. 68번(`OnPointerExit`)은 예약으로 남기고 쓰지 않습니다. 140은 15.2.2의 규칙대로 FR-40(110-116), FR-45(117, 118), FR-38.9(130-133) 뒤의 새 블록(140-149)을 엽니다.

#### 46.2 이벤트 레코드

18.1의 표에서 **8번을 `Pointer`로 정하고 9번은 쓰지 않는 예약으로 둡니다.** 호버 들어옴과 나감, 우클릭, 휠은 `Pointer`의 종류이므로 18.1의 `PointerEnter`(8), `PointerExit`(9) 행은 이 이벤트로 대체되고, `ContextMenu`(11)와 `Scroll`(15)은 구독 노드에 대해서는 이 이벤트가 맡습니다. 위젯에 붙는 제스처인 `LongPress`(10)와 드래그(12-14)는 18.1 그대로입니다. 끌기는 `Down`, `Move`, `Up`과 캡처(46.4)로 HTML 경로가 직접 만듭니다.

공통 머리 16바이트(`node_id`, `handler_id`) 뒤에 페이로드가 옵니다. 오프셋은 레코드 시작 기준이고 레코드는 72바이트 고정입니다. 가변 부분도, 문자열 참조도 없습니다(PR-4).

| 오프셋 | 칸 | 뜻 |
|---|---|---|
| 16 | `kind: u32` | `Move=1, Enter=2, Leave=3, Down=4, Up=5, Cancel=6, Wheel=7, ContextMenu=8`. 모르는 값은 `ProtocolError` |
| 20 | `pointer_id: u32` | 같은 손가락, 펜, 마우스 하나를 이어서 가리키는 값. 마우스는 1 |
| 24 | `pointer_type: u32` | `Mouse=1, Touch=2, Pen=3` |
| 28 | `x: f32` | 받는 노드의 왼쪽 위 모서리 기준, 단위 dp |
| 32 | `y: f32` | 위와 같음 |
| 36 | `buttons: u32` | 지금 눌려 있는 버튼의 비트마스크 |
| 40 | `button: u32` | 이 이벤트를 일으킨 버튼의 비트(`Down`, `Up`만). 그 밖의 종류는 0 |
| 44 | `modifiers: u32` | `Shift=1, Ctrl=2, Alt=4, Meta=8`. FR-12.1 `KeyDown`의 네 수정자와 같은 뜻 |
| 48 | `click_count: u32` | `Down`과 `Up`에서 연속 누름 횟수(1, 2, ...). 그 밖의 종류는 0 |
| 52 | `delta_x: f32` | `Wheel`만. 양수가 오른쪽 |
| 56 | `delta_y: f32` | `Wheel`만. 양수가 아래쪽 |
| 60 | `delta_mode: u32` | `Wheel`만. `Pixel=0`(dp), `Line=1`, `Page=2`(DOM과 같은 숫자). Compose가 주는 휠 이동량은 스크롤 단위(휠 한 칸이 1)이므로 Renderer는 `Line`으로 보냅니다. 창이 픽셀 이동량을 주는 플랫폼만 `Pixel`로 보내고, 그때는 좌표와 같이 dp(HTML 영역 안에서는 CSS px)로 나눕니다(). |
| 64 | `timestamp_nanos: u64` | 입력이 OS에서 발생한 시각. 단조 시계이고 `render_frame`의 `frame_time_nanos`와 같은 시계 |

- **버튼 비트.** `Primary=1, Secondary=2, Tertiary=4(가운데), Back=8, Forward=16`. Compose의 `PointerButtons`와 이름과 순서가 같고, DOM의 `buttons`와 숫자도 같습니다. Renderer는 `Back`과 `Forward`를 보조 버튼 하나로 합치거나 `Tertiary`로 바꾸지 않습니다. 포크 쪽 입력 수정(포크 PR #165, 진행 중)이 들어가기 전에는 플랫폼에 따라 뒤의 둘이 오지 않을 수 있고, 그 경우에도 오는 버튼의 비트는 위 표대로입니다.
- **`dblclick`은 Host가 만듭니다.** `Down`/`Up`의 `click_count`가 2가 되면 Host가 DOM `dblclick`을 일으킵니다. 간격과 거리의 기준은 OS 설정이므로 Renderer가 셉니다.
- **`ContextMenu`는 Renderer가 정합니다.** 플랫폼 관례대로 오른쪽 버튼 누름, macOS의 Control 누르고 클릭, 터치 길게 누르기, 메뉴 키를 이 종류로 보냅니다. 이때는 `Down`을 따로 보내지 않습니다. 소비되지 않으면 FR-33.1의 기본 메뉴 동작이 이어지고, 소비되면 메뉴를 띄우지 않습니다.
- **`Enter`와 `Leave`.** 마우스와 펜은 호버로, 터치는 접촉 전후로 옵니다(DOM의 `pointerenter`, `pointerleave`와 같습니다). 좌표는 들어오고 나간 순간의 포인터 자리이고 `Leave`의 좌표는 노드 밖일 수 있습니다. `:hover`는 Host가 `Enter`, `Leave`, `Move`로 계산하며 Renderer에는 호버 상태가 따로 없습니다.
- **`Cancel`.** OS가 입력을 가져갈 때(창 비활성, 시스템 제스처, 터치 취소) 한 번 옵니다. `Cancel`은 눌린 버튼을 해제한 것으로 치며, 캡처도 끝납니다.

#### 46.3 좌표

- 단위는 dp이고 Host는 dp를 CSS px로 씁니다. 원점은 받는 노드의 왼쪽 위입니다. 화면이나 창 좌표는 보내지 않습니다(18.1과 같은 이유로, Host는 창 위치를 모릅니다).
- 노드나 조상에 `Transform`(FR-41.1) 또는 3D 변환(FR-41.3)이 있으면 좌표는 **변환 전 노드 공간으로 되돌려** 보냅니다. 적중 판정이 그리는 모양을 따르는 것(FR-41.1 기준 5)과 같은 행렬의 역을 씁니다. 역행렬이 없는 변환(축소가 0)에서는 이벤트를 보내지 않습니다.
- **확대 배율(FR-43)은 걷어 냅니다.** `IslandZoom` `k`가 있는 HTML 영역 안에서는 좌표와 `Wheel`의 `Pixel` 델타를 `k`로 나눈 값, 곧 영역 기준 CSS px로 보냅니다. FR-43이 "포인터 좌표는 영역 기준 CSS px로 옵니다"라고 정한 것과 같은 값입니다. 영역 밖의 구독 노드는 `k = 1`로 칩니다. 이렇게 해야 Host가 배율을 모른 채 적중 판정을 그대로 할 수 있습니다.

#### 46.4 캡처와 합치기

- **캡처는 암묵적입니다.** `Down`을 받은 노드(`Down`을 구독한 노드)는 그 포인터의 `Up`이나 `Cancel`까지 모든 `Move`와 `Up`을 받습니다. 포인터가 노드 밖으로 나가도 마찬가지이고 좌표는 노드 밖(음수 포함)일 수 있습니다. 경계선 끌기처럼 빠르게 벗어나는 동작이 이것으로 됩니다. 캡처 중에는 다른 노드가 `Enter`, `Leave`, `Move`를 받지 않습니다. 캡처한 노드가 지워지면 이벤트는 조용히 버려지고 `Cancel`은 가지 않습니다. 받을 노드가 없기 때문입니다.
- 명시적 해제 명령은 두지 않습니다. 끝은 `Up`과 `Cancel`뿐이고, 경계 진입점도 명령도 늘지 않습니다(PR-2).
- **`Move`는 프레임당 노드마다 최대 한 건입니다.** 포인터 이벤트는 프레임보다 자주 오므로 합치지 않으면 한 프레임에 VirtualDom이 여러 번 돕니다(18.1의 `DragMove`와 같은 이유). Renderer가 가장 최근 위치, `buttons`, `modifiers`를 쥐고 있다가 프레임 시작에 한 건으로 보냅니다. `Wheel`은 합치지 않습니다. 휠 하나가 레코드 하나이고, 그 휠을 Compose가 처리하기 전에 같은 호출 안에서 보냅니다. 핸들러의 답이 그 휠에 대한 것이어야 하기 때문입니다(46.5, 이슈 #1116, [leader, 2026-12-03]). 트랙패드의 팬(Compose의 `PanStart`, `PanMove`, `PanEnd`, FR-80.1.5)도 `Wheel`로 보냅니다. `PanMove`의 이동량을 `delta_mode = Pixel`, 휠과 같은 부호(양수가 아래로 스크롤)로 싣고, `PanStart`와 `PanEnd`는 이동량이 없으므로 보내지 않습니다. 그래서 휠을 구독한 노드는 창이 트랙패드를 팬으로 보내도 지금처럼 트랙패드를 듣습니다. Linux X11의 트랙패드는 처음부터 휠로 오므로 이미 `Wheel`입니다. `Enter`, `Leave`, `Down`, `Up`, `Cancel`, `ContextMenu`는 합치지 않으며, 보내기 전에 쥐고 있던 `Move`를 먼저 내보내 순서가 바뀌지 않게 합니다. 합치는 상태는 노드마다 고정 크기라 정상 상태에서 할당하지 않습니다(NFR-9).
- 호출은 PR-1대로 같은 스레드의 `dispatch_event` 직접 호출이고, 큐나 스레드가 늘지 않습니다.

#### 46.5 소비

핸들러의 동기 반환값을 `Clicked`와 같이 읽습니다(FR-12). 0이 아니면 소비로 보아 그 이벤트는 위로 올라가지 않고, Compose의 클릭, 스크롤, 선택 같은 기본 동작도 하지 않습니다. 0이면 가장 가까운 구독한 조상으로, 그다음에는 평소 처리로 넘어갑니다. `Wheel`을 소비하지 않으면 감싸는 `ScrollColumn`이 스크롤합니다. IME 조합 중에도 포인터 이벤트는 막지 않습니다(키 이벤트와 다릅니다). 조합 자체를 바꾸지 않기 때문입니다.

`Wheel`의 소비는 그 휠에 적용됩니다. Renderer는 휠(그리고 트랙패드의 `PanMove`)을 받은 그 호출 안에서, 포인터와 구독 노드 사이의 어느 스크롤 컨테이너보다 먼저 구독 사슬(가장 깊은 구독 노드부터)에 보냅니다. 소비되면 그 휠로는 아무 컨테이너도 스크롤하지 않고, 소비되지 않으면 가장 안쪽 컨테이너가 스크롤합니다. 첫 휠도 마지막 휠도 같은 규칙입니다. 보내는 자리는 둘입니다. 가장 깊은 구독 노드가 스크롤 컨테이너 안에 있으면 그 노드의 차례에 보냅니다(Compose의 `Main` 단계는 안쪽부터이므로 컨테이너보다 먼저입니다). 구독 노드가 스크롤 컨테이너 바깥에 있으면, Renderer가 그 컨테이너의 스크롤 수정자 바로 안쪽에 둔 휠 관문의 차례에 보냅니다. 그 관문은 휠 구독 노드가 위에 있는 컨테이너에만 붙고, 휠 하나는 어느 길로든 한 번만 보냅니다. **Compose와 같은 예외가 하나 있습니다.** 앞의 휠로 시작한 부드러운 스크롤 애니메이션이 아직 도는 컨테이너는 다음 휠을 바로 자기 것으로 가져갑니다(Compose의 휠 스크롤 규칙). 그 휠도 구독 노드에 가지만, 소비해도 그 컨테이너의 스크롤을 막지 못합니다. 그 이동량을 막으려면 FR-80.1의 `PreScroll`로 가져갑니다. `PreScroll`은 애니메이션이 내는 이동량마다 오기 때문입니다. `Move`의 소비는 조상 구독 노드로 올라가는 것만 막고 Compose의 기본 동작은 막지 않습니다. 이동을 소비하면 주변의 클릭이 취소되기 때문입니다().

**자식이 스크롤하는 동안의 터치.** 안쪽 스크롤 컨테이너가 끌기를 가져간 뒤에도, 그 포인터를 받던 조상 구독 노드는 `Up`까지 `Move`를 받습니다(프레임당 한 건, 자기 좌표). 컨테이너가 끌기를 가져간 것은 `Cancel`이 아닙니다. Renderer는 Compose가 그 변화를 소비했는지로 포인터 레코드를 거르지 않기 때문입니다. `Cancel`은 46.2대로 OS나 플랫폼이 입력을 가져갈 때만 옵니다(Android의 부모 뷰가 가로챌 때, iOS의 시스템 제스처, 창이 비활성이 될 때). 그래서 조상이 받는 `Move`의 위치는 손가락의 위치이지 내용의 위치가 아니며, 내용도 같이 움직입니다. 당겨서 열기처럼 스크롤과 나눠 가져야 하는 동작은 `Move`가 아니라 FR-80.1로 만듭니다(이슈 #1116, [leader, 2026-12-03]).

#### 46.6 수용 기준

1. 구독한 노드만 이벤트를 받습니다. 구독하지 않은 노드에는 포인터 입력 수정자가 붙지 않습니다(인터프리터 단위 테스트, fr46_unsubscribed_node_gets_no_pointer_modifier).
2. 마스크에 든 종류만 옵니다. `Down|Up`만 구독한 노드는 `Move`를 받지 않고 호버 추적도 켜지 않습니다(fr46_only_masked_kinds_are_sent).
3. 마우스가 노드에 들어오면 `Enter`, 안에서 움직이면 `Move`, 나가면 `Leave`가 순서대로 한 번씩 옵니다. `x`, `y`는 노드 기준 dp입니다(fr46_hover_enter_move_leave_in_order).
4. 한 프레임 안의 `Move` 수십 건이 한 건으로 오고, 위치는 마지막 값입니다. 그 사이에 `Down`이 끼면 `Down` 앞에 `Move`가 먼저 갑니다(fr46_moves_coalesce_to_one_per_frame, fr46_pending_move_flushes_before_down).
5. `Primary`, `Secondary`, `Tertiary`, `Back`, `Forward`를 각각 누르면 `button`과 `buttons`가 위 비트대로 옵니다. `Back`이 `Secondary`나 `Tertiary`로 합쳐지지 않습니다(fr46_button_bits_match_compose_pointer_buttons).
6. 같은 자리를 빠르게 두 번 누르면 두 번째 `Down`과 `Up`의 `click_count`가 2입니다(fr46_double_press_reports_click_count_two).
7. Control 누르고 클릭(macOS)과 오른쪽 버튼 누름이 각각 `ContextMenu` 한 건이고 `Down`은 나가지 않습니다. 핸들러가 소비하면 기본 메뉴가 뜨지 않습니다(fr46_context_menu_kind_and_consume).
8. `Wheel`은 `delta_x`, `delta_y`, `delta_mode`를 싣고 휠 하나에 한 건으로 옵니다. 소비하지 않으면 감싸는 `ScrollColumn`이 스크롤합니다(fr46_wheel_is_sent_once_per_wheel_event_and_passes_through).
9. `Down`을 받은 노드는 포인터가 밖으로 나가도 `Up`까지 `Move`를 받고, 그동안 다른 노드는 `Enter`, `Move`를 받지 않습니다(fr46_capture_keeps_moves_after_leaving_bounds).
10. `Cancel`이 오면 눌림과 캡처가 끝납니다. 캡처한 노드가 지워지면 에러 없이 버려집니다(fr46_cancel_ends_capture, fr46_removed_capture_node_drops_silently).
11. `rotate(30deg)`한 노드에서 좌표가 변환 전 공간으로 옵니다. 역행렬이 없는 변환에서는 이벤트가 가지 않습니다(fr46_coordinates_are_mapped_back_through_transform).
12. `k = 1.5`인 HTML 영역 안의 좌표와 `Pixel` 휠 델타가 `k`로 나눠진 CSS px입니다(fr46_island_pointer_coordinates_exclude_zoom).
13. 소비한 이벤트는 조상에게 올라가지 않고, 소비하지 않은 것은 가장 가까운 구독한 조상에게 갑니다. `Enter`, `Leave`는 올라가지 않습니다(fr46_unconsumed_bubbles_to_subscribed_ancestor).
14. 모르는 `kind`는 `ProtocolError`이고 프로세스는 계속 돕니다(nfr7_unknown_pointer_kind_is_a_protocol_error).
15. 터치에서 `Enter`는 `Down` 앞, `Leave`는 `Up` 뒤에 옵니다. 실제 마우스, 펜, 터치의 입력 확인과 `Back`/`Forward` 버튼은 기기에서 손으로 확인하고 §6과 같은 방식으로 기록합니다.
16. 구독한 노드 천 개가 있는 장면에서 포인터를 움직이는 프레임의 시간이 NFR-9 예산 안이고, 정상 상태 할당이 0입니다. 수치를 이 항목에 기록합니다.
17. `ScrollColumn`을 감싼 `Box`가 휠을 구독하고 소비하면, 첫 휠부터 `ScrollColumn`이 움직이지 않습니다. 소비를 멈춘 다음 휠부터는 바로 그 휠이 `ScrollColumn`을 움직이고, 먹히는 휠이 없습니다(fr46_wheel_consumption_applies_to_the_same_wheel).
18. `ScrollColumn` 안의 구독 노드와 바깥 구독 노드가 둘 다 휠을 구독하면 안쪽이 먼저 받고, 안쪽이 소비하면 바깥은 받지 않으며 컨테이너도 움직이지 않습니다(fr46_inner_wheel_subscriber_is_asked_first).
19. 앞의 휠로 부드러운 스크롤 애니메이션이 도는 `ScrollColumn` 위에서 다음 휠은 구독 노드가 소비해도 그 컨테이너를 움직이고, 같은 구독 노드가 FR-80.1의 `PreScroll`을 다 가져가면 움직이지 않습니다(fr46_wheel_during_a_scroll_animation_follows_compose).
20. 휠 구독 노드가 없는 화면의 스크롤 컨테이너에는 휠 관문이 붙지 않습니다(fr46_no_wheel_gate_without_a_wheel_subscriber).
21. 장면에 보낸 트랙패드의 `PanMove`가 휠 구독 노드에 `Wheel`, `delta_mode = Pixel`로 오고, `PanStart`와 `PanEnd`는 오지 않습니다(fr46_trackpad_pan_is_sent_as_wheel).
22. 터치로 안쪽 `ScrollColumn`을 끄는 동안 바깥 구독 노드가 `Up`까지 `Move`를 프레임당 한 건씩 받고 `Cancel`을 받지 않습니다(데스크톱 렌더러 테스트의 터치 입력, fr46_ancestor_keeps_moves_while_a_child_scroll_drags). Android(계측 또는 Robolectric, fr46_android_ancestor_keeps_moves_while_a_child_scroll_drags)에서도 같고, iOS는 시뮬레이터에서 손으로 확인해 이 항목에 적습니다.
23. **NFR-9 측정: 합치지 않는 휠의 비용.** 휠을 구독한 노드가 바깥과 안쪽에 하나씩 있는 화면에서, 트랙패드가 240Hz로 보내는 휠을 60Hz 프레임으로 2초 이어 가면: 프레임당 Host 호출 수가 그 프레임에 창이 전한 휠 수 × 구독 사슬에서 그 휠을 받은 노드 수(이 배치에서 4 × 2 = 8) 이하이고, 휠 하나가 사슬에서 두 번 보내지는 일이 없으며, 정상 상태 할당이 Host와 Renderer 모두 0이고, 그 호출들에 쓴 Host 시간의 합이 프레임 시간 예산의 10%(NFR-9) 안입니다. 프레임당 호출 수, 호출당 p50과 p99, 프레임당 합계를 이 항목에 적습니다(fr46_nfr9_trackpad_wheel_calls_per_frame_are_bounded).

#### 46.7 비용

이벤트 태그 하나(8), 속성 둘(67 재사용, 140), 이벤트 페이로드 모양 하나. 구독하지 않은 화면에는 비용이 없습니다. `pointer_id`는 터치와 펜에서 플랫폼이 준 포인터 번호이고, 접촉이 끝나면 다른 접촉이 다시 쓸 수 있습니다. 다중 터치에서는 접촉마다 따로 `Enter`, `Down`, `Up`, `Leave`가 옵니다. 휠을 합치지 않으므로 트랙패드에서는 프레임당 휠 레코드가 한 건보다 많습니다. 답이 그 휠에 대한 것이려면 피할 수 없는 비용이고, 그 상한과 실제 값은 46.6 기준 23이 잽니다. 휠을 구독하지 않은 노드에는 여전히 아무것도 가지 않습니다.

### FR-47 커서 모양과 글자 선택 가능 여부 (`Agreed`, dioxus-compose 소유자 결정 D8, 이슈 #116)

요청한 쪽: dioxus-compose FR-34.5. CSS `cursor`와 `user-select`는 Host가 상속까지 풀어 계산한 값을 노드마다 보내면 됩니다. 속성 둘이고 새 위젯도 새 경계 진입점도 없습니다.

번호: 속성 `Cursor` 141, `UserSelect` 142(FR-46의 140 뒤, 15.2.2의 140-149 블록).

#### 47.1 `Cursor`

- 값은 `u32` 열거형이고 CSS `cursor` 키워드와 이름이 같습니다. `Auto=0, Default=1, Pointer=2, Text=3, VerticalText=4, Crosshair=5, Move=6, Grab=7, Grabbing=8, NotAllowed=9, NoDrop=10, Wait=11, Progress=12, Help=13, ContextMenu=14, Cell=15, Copy=16, Alias=17, AllScroll=18, ZoomIn=19, ZoomOut=20, ColResize=21, RowResize=22, EResize=23, NResize=24, NeResize=25, NwResize=26, SResize=27, SeResize=28, SwResize=29, WResize=30, EwResize=31, NsResize=32, NeswResize=33, NwseResize=34, None=35`. 모르는 값은 `ProtocolError`이고 그 속성만 버립니다.
- 상속은 Host의 일입니다. CSS의 `cursor`는 상속되는 속성이므로 Host가 계산해 노드마다 보냅니다. Renderer는 상속을 따로 풀지 않습니다. `url(...)` 형태의 그림 커서는 이 속성에 없고, 그 경우 Host는 목록의 마지막 키워드를 보냅니다.
- 포인터 아래의 노드 중 가장 깊은, `Auto`가 아닌 `Cursor`를 가진 노드의 값이 보입니다. 모두 `Auto`이면 그 자리의 위젯이 정합니다(`TextField`는 `Text`, 그 밖은 `Default`). 포인터 캡처 중(FR-46.4)에는 캡처한 노드의 값이 보입니다. 끌기 중에 커서가 깜빡이며 바뀌지 않게 하려는 것입니다.
- 플랫폼에 같은 모양이 없으면 가장 가까운 모양으로 바꿉니다. 짝은 플랫폼 계층의 표로 두며 모든 값에 대해 정해져 있어야 합니다. 예: Windows의 `ZoomIn`은 돋보기가 없으므로 `Crosshair`, `Grab`/`Grabbing`은 손 모양 `Pointer`. 이 표를 빠뜨린 값은 `Default`로 그려지고 시험이 실패해야 합니다. 터치만 있는 기기(iOS, Android)에서는 속성이 받아들여지고 아무것도 하지 않습니다. 마우스를 연결한 iPad와 Android는 그 플랫폼의 포인터 아이콘 API를 씁니다.
- 창에 커서를 적용하는 코드는 창 코드이므로 포크에 둡니다(INTENT D19). 이 저장소는 값을 포크의 호출로 넘기는 접합부만 가집니다.

#### 47.2 `UserSelect`

- 값은 `Auto=0, None=1, Text=2, All=3`입니다. Host가 CSS 상속을 풀어 보냅니다(`Auto`는 CSS의 `auto`).
- FR-33과 합치는 규칙입니다. 앱 화면의 기본은 "고를 수 없음"이고 HTML 영역의 기본은 CSS의 `auto`, 곧 "고를 수 있음"입니다. 그래서 `AbsoluteBox` 영역 뿌리(`IslandZoom`을 가진 노드, FR-43)는 `UserSelect`가 `None`이 아니면 스스로 `SelectionContainer`처럼 선택 영역 하나를 엽니다. 그 밖의 노드는 `UserSelect`로 이 영역을 좁히거나 넓힙니다.
  - `Text`: 그 노드 아래의 글자를 `SelectionContainer` 안에 둡니다. 이미 위에 영역이 있으면 변화가 없습니다.
  - `None`: Compose의 `DisableSelection`에 해당합니다. 그 노드 아래의 글자는 위의 영역이 있어도 골라지지 않고, 끌기 시작점도 되지 않습니다. 그 안의 버튼과 컨트롤은 평소처럼 눌립니다(FR-33 기준 5와 같습니다).
  - `All`: 그 노드 아래를 한 번 누르면 노드의 글자 전체가 선택됩니다. 선택을 일부만 할 수 없습니다. 안정 API로 되지 않으면 어댑터 파일 하나에 가두고 버전을 고정합니다(NFR-6).
  - `Auto`: 부모를 따릅니다.
- 선택 상태는 Renderer의 것입니다(D5, FR-33). 속성은 "고를 수 있는가"만 정하고 선택 범위는 Host로 가지 않습니다. 복사도 FR-33과 같이 Renderer가 플랫폼 클립보드에 직접 합니다.
- `TextField`의 입력란 선택에는 영향이 없습니다. CSS에서 `user-select: none`이어도 입력란 안의 글자는 고를 수 있는 것과 같습니다.

#### 47.3 수용 기준

1. 열한 개의 대표 키워드(`Pointer`, `Text`, `Crosshair`, `Move`, `Grab`, `Grabbing`, `NotAllowed`, `Wait`, `ColResize`, `NwseResize`, `None`)가 설정된 노드 위에서 플랫폼 커서가 바뀌고, 노드를 벗어나면 되돌아옵니다. 데스크톱 셋은 창을 띄워 커서 이름을 읽는 시험으로, 그리기는 수동으로 확인합니다(fr47_cursor_keyword_reaches_the_window_cursor).
2. 모든 `Cursor` 값에 대해 세 데스크톱 플랫폼의 짝이 정해져 있습니다(fr47_every_cursor_value_has_a_platform_mapping).
3. 겹친 두 노드에서 가장 깊은 `Auto`가 아닌 값이 보이고, 캡처 중에는 캡처한 노드의 값이 포인터가 밖에 있어도 유지됩니다(fr47_deepest_cursor_wins_and_capture_pins_it).
4. 모르는 `Cursor` 값은 `ProtocolError`이고 프로세스는 계속 돕니다(nfr7_unknown_cursor_value_is_a_protocol_error).
5. HTML 영역의 글자는 기본으로 끌어서 골라지고 복사됩니다. `UserSelect::None`인 노드 아래의 글자는 골라지지 않고, 그 안의 버튼은 눌립니다(fr47_island_text_selectable_by_default, fr47_user_select_none_blocks_selection_but_not_controls).
6. `UserSelect::All`인 노드를 누르면 그 노드의 글자 전체가 선택되고, 복사하면 전체가 클립보드에 들어갑니다(fr47_user_select_all_selects_the_whole_node).
7. 선택 중과 복사에서 Host로 가는 이벤트가 없습니다(FR-33 기준 3과 같음, fr47_selection_sends_nothing_to_the_host).
8. 터치 기기에서 `Cursor`는 에러 없이 무시됩니다.

#### 47.4 비용

속성 둘(141, 142). 열거형 두 개. 렌더러 쪽에서는 포인터 아래 노드의 `Cursor` 조회와 영역 뿌리의 선택 영역 하나. 노드마다 붙는 비용은 속성이 있을 때만이고, 없는 화면에는 없습니다.

**누르는 컨테이너와 HTML 버튼의 글자**(). `OnClick`을 가진 컨테이너는 버튼과 같이 선택 영역에 들어가지 않습니다. 그 안의 글자는 끌거나 두 번 눌러도 골라지지 않고, 누르기는 그대로입니다. HTML 영역의 `<button>`은 브라우저와 같이 Host가 `UserSelect::None`을 계산해 보냅니다. 수용 기준: 선택 영역 안의 `on_click` 컨테이너 글자를 두 번 눌러도 아무것도 골라지지 않고 클릭은 한 번씩 갑니다(fr47_pressable_container_text_is_not_selectable).

### FR-48 `@font-face`: Host가 글꼴 바이트를 등록하고 글꼴 목록에서 씁니다 (`Agreed`, dioxus-compose 소유자 결정 D8, 이슈 #116)

요청한 쪽: dioxus-compose FR-34.5. 아이콘 글꼴(codicon 등)과 `@font-face`로 받은 글꼴을 Host가 한 번 등록하고, 돌려받은 id를 FR-40의 글꼴 목록에 넣고 싶습니다.

**새 경계 진입점도 새 명령도 필요 없습니다.** 길은 이미 있습니다. FR-16.2의 `RegisterAsset`과 `ReleaseAsset`, FR-16.4의 `asset(kind, bytes)`, FR-23.2의 `AssetKind::Font`, FR-40의 `FontRef::Asset(id)`입니다. 이 항목이 하는 일은 그 길이 `@font-face`가 요구하는 모든 경우에 맞는다는 것을 규칙과 수용 기준으로 못 박는 것입니다(PR-2 그대로).

#### 48.1 규칙

1. **등록은 `asset(AssetKind::Font, bytes)`입니다.** 돌려받는 id는 FR-40의 `font` 목록의 `Asset(id)`에 그대로 넣습니다. 같은 바이트는 같은 id입니다(FR-16.4 3). 글꼴 파일이 TrueType, OpenType(`.ttf`, `.otf`), 그리고 그 모음(`.ttc`)인지는 Renderer가 바이트로 알아보며, 그 종류를 `kind`에 따로 싣지 않습니다. WOFF와 WOFF2는 Host가 풀어서 보냅니다(풀기는 CSS 쪽 도구가 하는 일이고 Renderer는 압축을 모릅니다). 풀지 않은 WOFF와 WOFF2 바이트는 모든 플랫폼에서 `ProtocolError`이고 등록되지 않습니다. Skia가 WOFF를 읽을 수 있는 플랫폼도 같습니다. 같은 바이트가 어떤 OS에서는 그려지고 다른 OS에서는 거절되지 않게 동작을 하나로 둡니다(리더 결정 2026-12-03). 알아볼 수 없는 바이트도 `ProtocolError`이고 그 id는 등록되지 않습니다. Android도 같습니다. 플랫폼의 글꼴 읽기가 읽지 못한 파일 대신 시스템 글꼴을 돌려주더라도, Renderer가 바이트를 글꼴로 알아보지 못하면 등록하지 않습니다.
2. **굵기와 기울임은 파일에서 읽습니다.** 한 글꼴 패밀리의 굵기마다 파일이 따로이면 Host가 `@font-face`마다 등록하고, FR-40의 목록에 CSS가 고른 face의 id를 넣습니다. 레코드에 굵기와 기울임 칸을 새로 만들지 않습니다. 가변 글꼴은 `wght` 축을 `font_weight`가 정하는 값으로 씁니다. Android도 같습니다. Android의 글꼴 읽기는 축을 따로 지정해야 하므로, Renderer가 굵기마다 그 값의 `wght`로 face를 만듭니다(리더 결정 2026-12-03).
3. **목록의 해석은 FR-40 그대로입니다.** 앞에서부터 처음 해석되는 것을 쓰고, 없는 id는 `ProtocolError`와 함께 다음 항목으로 넘어갑니다. 글꼴에 없는 글자(글리프)는 목록의 다음 글꼴로 넘어가는 것이 CSS의 규칙입니다. 아이콘 글꼴은 사설 영역 글자만 갖고 있어서 이 규칙이 그대로 필요합니다.
4. **사설 영역(U+E000 이후)도 그 글꼴로 그립니다.** 기본 글꼴 쪽이 먼저 글리프를 낚아채지 않도록, 목록 앞의 글꼴이 글자를 가지고 있으면 그것을 씁니다.
5. **수명.** 등록한 글꼴은 `ReleaseAsset(id)`까지 살고 Host가 소유합니다(FR-16.2 4). `'static` 바이트를 쓰는 `asset()`(FR-16.4)은 Host가 끝날 때까지 두는 것이 기본이고, 쓰다가 내리고 싶은 경우를 위해 `release_asset(id)`를 작성 API에 둡니다. 새 경계 진입점이 아니라 배치에 `ReleaseAsset`을 싣는 길입니다. 내린 글꼴의 id를 목록에 둔 텍스트는 다음 갱신에서 규칙 3대로 다음 글꼴로 넘어가고 `ProtocolError`가 한 번 옵니다. 글꼴을 내려도 이미 지난 프레임의 그림이 깨지지 않고, 다음 프레임부터 바뀝니다. **글꼴을 내리면 바이트도 놓습니다**(리더 결정 2026-12-03). `register_owned`로 넘긴 바이트(`@font-face`에서 읽은 글꼴)는 Host가 내리는 순간 해제하고, Renderer는 `ReleaseAsset`을 받으면 그 글꼴의 바이트와 face를 어디에도 붙잡아 두지 않습니다. 내린 뒤에도 프로세스가 끝날 때까지 남는 바이트는 결함입니다. `'static` 바이트는 Host 쪽에 해제할 것이 없고, Renderer 쪽 복사본은 같이 놓습니다.
6. **측정과 그리기가 같은 글꼴을 풉니다**(FR-40). 등록한 글꼴이 아직 디코딩 전이어도 측정 호출(PR-2.1)이 그리기와 같은 값을 돌려줍니다. Renderer는 등록 호출 안에서 바이트를 복사하고 글꼴 얼굴을 한 번 만듭니다(FR-16.2 2). 글꼴 목록을 푸는 규칙과 그 문제 보고는 글자를 그리는 모든 위젯에 같습니다. `Text`, 버튼 라벨, `TextField`, 코드 편집기, 측정 호출이 한 해석을 쓰고, 어느 것도 문제를 버리지 않습니다. 위젯이 풀어 둔 글꼴 목록은 그 목록이 가리키는 에셋이 무엇인지(등록, 해제, 같은 id의 재등록)에 따라 다시 풀립니다. 등록된 에셋의 개수로 판단하지 않습니다. 개수는 한 배치에서 하나를 내리고 하나를 등록하면 그대로이기 때문입니다(리더 결정 2026-12-03).
7. 글꼴 패밀리 이름으로 찾는 길을 만들지 않습니다. 이름 해석은 Host의 `@font-face` 표(CSS)가 하고 Renderer에는 id만 옵니다. `System(name)`은 시스템에 설치된 패밀리용이고 등록한 글꼴과 섞이지 않습니다.

#### 48.2 수용 기준

1. codicon 같은 아이콘 글꼴 바이트를 `asset(AssetKind::Font, ...)`로 등록하고 `font`의 목록 `[Asset(id), Generic(SansSerif)]`을 쓴 텍스트의 사설 영역 한 글자가 그 글꼴로 그려지고 크기가 0이 아닙니다. 너비가 그 글꼴의 advance와 같고, 화면을 찍은 그림에서 그 글리프의 모양이 그 자리에 있습니다(fr48_registered_icon_font_draws_private_use_glyph, FR-40 기준 2와 같은 확인).
2. 같은 바이트를 두 번 등록하면 같은 id가 나오고 두 번째 등록은 큐에 들어가지 않습니다(fr48_same_font_bytes_register_once).
3. 굵기가 다른 두 파일을 등록하고 두 텍스트가 각자의 id를 쓰면 다른 굵기로 그려집니다. 가변 글꼴에 `font_weight` 300과 700을 주면 다른 굵기로 그려지고, Android에서도 같습니다(fr48_weight_comes_from_the_font_file). 같은 패밀리의 보통 파일과 기울임 파일을 스택에 두면 `italic` 텍스트는 기울임 파일로 그려집니다(fr48_slant_comes_from_the_font_file).
4. 글리프가 없는 글자는 목록의 다음 글꼴로 넘어갑니다(fr48_missing_glyph_falls_to_next_font).
5. `ReleaseAsset` 뒤 그 id를 쓰는 텍스트는 `ProtocolError`와 함께 다음 글꼴로 그려지고 프로세스는 계속 돕니다. `Text`, 버튼 라벨, `TextField`, 코드 편집기가 모두 그렇고, 측정 호출도 다음 글꼴의 값을 돌려줍니다. 오류는 노드마다 한 번이고, 측정 호출에서는 요청이 몇 번이든 한 번입니다(fr48_released_font_falls_back_with_protocol_error).
6. 알아볼 수 없는 바이트는 Android를 포함한 모든 플랫폼에서 `ProtocolError`이고 등록되지 않습니다(nfr7_garbage_font_bytes_are_a_protocol_error). 풀지 않은 WOFF와 WOFF2 바이트도 모든 플랫폼에서 `ProtocolError`이고 등록되지 않습니다(nfr7_woff_font_bytes_are_a_protocol_error).
7. 등록된 글꼴을 쓰는 텍스트의 측정값과 그린 값이 같습니다(FR-40 기준 1을 글꼴 에셋으로 반복). 글꼴을 등록한 배치 바로 뒤, 그 글꼴로 아직 아무 텍스트도 그려지지 않았을 때의 측정값도 나중에 그린 값과 같습니다(fr48_measure_and_draw_agree_for_registered_font).
8. 정상 프레임(등록도 해제도 없는)에서 Host 쪽 할당이 0입니다(NFR-9, fr48_a_frame_naming_a_registered_font_allocates_nothing).
9. `register_owned`로 등록한 글꼴을 `release_asset`으로 내리면 다음 배치 뒤 Host가 그 바이트를 해제하고, Renderer도 `ReleaseAsset` 뒤 그 바이트를 붙잡아 두지 않습니다(fr48_released_owned_font_bytes_are_freed, fr48_a_released_font_lets_go_of_its_bytes).
10. 한 배치에서 글꼴 하나를 내리고 다른 에셋을 등록해 등록 개수가 그대로여도, 내린 글꼴을 쓰던 `TextField`와 코드 편집기가 다음 글꼴로 넘어가고 `ProtocolError`를 냅니다(fr48_font_cache_follows_asset_identity).
11. **플랫폼 범위**(리더 결정 2026-12-03). SPEC이 정한 모든 Renderer에서 확인해야 `Done`입니다.
    - 데스크톱 JVM(개발 셸, GraalVM 이미지와 같은 소스): 기준 1부터 7, 9, 10의 시험이 `./kotlin test -p jvm`에서 통과합니다(`FontAssetTest`, `FontStackTest`).
    - Kotlin/Native macOS(Skia, CoreText), Linux(Skia, FreeType), Windows(Skia, DirectWrite): 기준 1, 3, 4, 6, 7의 같은 이름 시험이 공유 시험 파일로 각 모듈의 `./kotlin test -m macos`, `-m linux`, `-m windows`에서 통과합니다.
    - iOS: 같은 공유 시험이 시뮬레이터의 `./kotlin test -m ios`에서 통과합니다.
    - Web(Kotlin/Wasm, 같은 Skia 파일): 같은 공유 시험이 브라우저에서 통과합니다.
    - Android: Galaxy Z Flip 4(SM-F721N)에서 adb로 확인합니다(fr48_android_device_check). 시험 화면을 띄워 `screencap`으로 기준 1의 글리프와 기준 3의 가변 글꼴 300, 700의 다른 굵기를 확인하고, 깨진 바이트와 WOFF를 등록했을 때 logcat에 `ProtocolError`가 하나씩 나오고 `FATAL EXCEPTION`이 없음을 확인합니다(기준 6). 사람 손으로 확인하는 항목이며, 결과는 날짜와 기기, 빌드를 이 줄 아래에 적습니다.
    - Rust 쪽 기준 2, 8, 9는 `cargo test`에서 통과합니다.
    - **결과(2026-12-27).** Android 기기 확인만 남았습니다. JVM의 기준 시험, macOS와 Linux와 iOS와 Web의 공유 시험 일곱, Rust 시험 셋은 9d7e62c47의 CI 51991514139에서 통과했습니다. Windows의 공유 시험 일곱은 1e4e7071e의 CI 51922386020(DirectWrite, MSVC로 링크한 실행 파일)에서 통과했습니다. macOS, iOS, Windows 작업은 글꼴과 무관한 다른 시험 때문에 빨간색이었습니다.

#### 48.3 비용

새 레코드도 태그도 없습니다. 스키마 해시가 움직이지 않습니다. 작성 API에 `release_asset(id)` 하나. Renderer는 글꼴 바이트의 형식 판별(WOFF와 WOFF2 거절 포함, 모든 플랫폼에서 같은 판별)과 가변 글꼴 축 지정(Android 포함)이 필요합니다. Host는 `register_owned`의 바이트를 해제할 수 있게 소유해야 합니다. Kotlin/Native와 iOS, Web에서 돌 공유 글꼴 시험 파일 하나와 Android 기기 확인 하나가 늘어납니다.

#### 48.4 늦게 싣는 글꼴 (`Draft`, 이슈 #1057)

요청한 쪽: Ember NFR-L1(darkpyonix-ember #1082). 한글 글꼴은 한 face가 1.5 MB를 넘고, 앱이 쓰는 글자 대부분은 KS X 1001의 2,350자 안에 있습니다. 앱은 작게 줄인 face를 먼저 싣고 원본 face는 그 뒤에 두고 싶습니다. 그런데 지금의 글꼴 목록과 `FontStack`은 모든 face의 바이트를 첫 배치에 실어야 하고, 싣지 않으면 줄인 face에 없는 글자(똠, 쀍)가 OS 글꼴로 그려집니다. 이 항목은 바이트를 필요할 때 싣는 후보를 둡니다.

1. **후보 종류 `LazyAsset(id)`(`FONT_REF_LAZY_ASSET = 4`).** FR-40의 글꼴 목록과 `FontStack`의 패밀리에 쓸 수 있습니다. `id`는 바이트를 아직 보내지 않은 글꼴 에셋의 id입니다.
2. **작성 API.** `lazy_asset(AssetKind::Font, bytes) -> u32`는 같은 바이트를 `asset()`이 받을 id를 돌려주고, 아무것도 등록하지 않으며, 바이트를 기억해 둡니다. `FontStack::lazy_family(ids)`는 그 id들로 늦게 싣는 패밀리를 둡니다. 같은 바이트가 이미 `asset()`으로 등록되어 있으면 그 후보는 처음부터 `Asset(id)`처럼 동작합니다.
3. **Renderer.** 바이트가 오기 전의 늦은 후보는 없는 후보로 셉니다. 어떤 글자의 글리프가 그 앞의 실린 후보 어디에도 없으면, 그 늦은 후보의 id로 `AssetWanted(id)` 이벤트(이벤트 71, 페이로드 46: `asset_id u32`)를 id마다 한 번 보냅니다. 바이트가 오기 전까지 그 글자는 목록의 늦은 후보 뒤로 넘어가지 않습니다. OS 글꼴이나 기본 글꼴로 대신 그리지 않고, 그 프레임에는 빈 자리(글리프 없음 표시)로 둡니다.
4. **Host.** `AssetWanted(id)`를 받으면 다음 배치에 기존 `RegisterAsset(id, bytes)`를 싣습니다(FR-16.2). 새 명령은 없습니다. 모르는 id의 요청은 무시하고 `ProtocolError`를 한 번 냅니다.
5. **바이트가 온 뒤.** 그 후보는 `Asset(id)`와 같고, 그 목록을 쓰는 텍스트는 다시 측정되고 다시 그려집니다. 측정과 그리기는 늦은 후보가 실리기 전에도 뒤에도 같은 값을 냅니다(FR-40, 규칙 6).
6. **수명.** 한 번 실린 늦은 글꼴은 `ReleaseAsset(id)`까지 삽니다(규칙 5). 내린 뒤 그 글꼴이 다시 필요해지면 다시 `AssetWanted(id)`를 보냅니다.
7. **그릴 face가 하나도 없는 텍스트는 프레임을 잠시 붙듭니다(#1086, 리더 결정 2026-11-27).** 어떤 텍스트가 쓰는 글꼴(테마의 역할 글꼴이든 텍스트의 글꼴 목록이든)의 **첫** 패밀리가 늦은 후보이고 그 바이트가 아직 없으면, Renderer는 `AssetWanted`를 보낸 뒤 바이트가 올 때까지 창에 새 그림을 내지 않고 바로 앞에 그린 그림(첫 그림이면 아무것도 없는 화면)을 그대로 둡니다. 조합, 측정, 배치, 이벤트 처리는 그동안에도 계속합니다. 바이트가 온 프레임부터 그 글꼴로 그립니다. 기다림은 그 요청을 처음 낸 프레임부터 **최대 300 ms**이고, 그 뒤에는 규칙 3대로 빈 자리로 그리며 계속 진행합니다. 그래서 오지 않는 글꼴이 창을 얼리지 못합니다. 첫 패밀리가 실려 있고 그 뒤의 늦은 후보만 기다리는 경우(줄인 face 뒤의 원본)는 붙들지 않고 규칙 3을 따릅니다. 이 규칙으로 앱은 역할 글꼴을 늦은 패밀리만 가진 스택으로 둘 수 있습니다(`Theme::with_font(TypeRole::Mono, FontStack::new().lazy_family([..]).register())`). 그 역할의 텍스트나 그 역할을 쓰는 구성요소(코드 편집기)가 처음 그려질 때만 바이트가 가고, 그 첫 그림부터 그 글꼴입니다. 새 API도 스키마 변경도 없습니다.

수용 기준:

1. `[줄인 face, LazyAsset(원본)]` 스택을 쓴 첫 배치에 원본의 바이트가 없습니다(fr48_4_lazy_face_bytes_stay_on_the_host).
2. 줄인 face에 없는 글자(똠, 쀍)를 그리면 `AssetWanted`가 한 번 나가고, 다음 배치 뒤 그 글자가 원본 face로 그려집니다. 그 사이에도 OS 글꼴로 그려지지 않습니다(fr48_4_missing_glyph_loads_the_lazy_face_never_the_os_font).
3. 같은 프레임에 여러 텍스트가 같은 늦은 후보를 필요로 해도 요청은 한 번입니다(fr48_4_lazy_face_is_requested_once).
4. 실리기 전과 뒤의 측정값이 각각 그 순간의 그린 값과 같습니다(fr48_4_measure_and_draw_agree_across_the_load).
5. 줄인 face에 있는 글자만 쓰는 화면에서는 요청이 나가지 않습니다(fr48_4_covered_text_requests_nothing).
6. 인코딩 후 디코딩한 후보와 이벤트가 같습니다(fr10_lazy_asset_font_ref_round_trips).
7. 첫 패밀리만 늦은 스택을 `Mono` 역할 글꼴로 둔 테마에서, `Mono` 텍스트가 없는 화면은 요청을 내지 않고, `Mono` 텍스트가 나오면 요청이 한 번 나갑니다(fr48_4_a_lazy_theme_font_is_asked_for_only_when_its_role_is_drawn).
8. 그 바이트가 오기 전의 그림은 앞 그림 그대로이고(첫 그림이면 빈 화면), 빈 자리 상자가 화면에 나오지 않으며, 바이트가 온 뒤의 그림은 그 글꼴로 그립니다(fr48_4_a_text_with_no_face_holds_the_frame_until_its_font_arrives).
9. 바이트가 오지 않으면 첫 요청부터 300 ms 뒤에 빈 자리로 그려 나갑니다(fr48_4_a_font_that_never_arrives_holds_the_frame_at_most_300_ms).
10. 첫 패밀리가 실린 스택의 늦은 후보를 기다리는 동안에는 붙들지 않습니다(fr48_4_a_loaded_first_family_never_holds_the_frame).

비용: 후보 종류 하나(4), 이벤트 하나(71), 페이로드 하나(46). 스키마 해시가 움직이므로 스키마 잠금 아래에서 합칩니다. 작성 API에 `lazy_asset`과 `FontStack::lazy_family`.

### FR-49 `Mask` 수정자: CSS `mask-image` (`Agreed`, dioxus-compose 소유자 결정 D8, 이슈 #116, #929)

요청한 쪽: dioxus-compose FR-34.5. CSS `mask-image`는 이미지나 그라데이션의 알파로 상자와 자식을 가리는 동작입니다. 자식까지 한 묶음으로 합성한 뒤에 적용해야 하므로 `Alpha`(FR-42)와 같은 종류의 수정자입니다.

번호: 수정자 `Mask` 46(이슈 #929). 속성도 명령도 이벤트도 늘지 않습니다.

#### 49.1 값

가변 길이 `SetModifier` 규칙(FR-41.1, `28 + 8k`바이트)에서 값 24바이트이므로 `k = 1`입니다(`Shadow`와 같음).

| 오프셋(값 기준) | 칸 | 뜻 |
|---|---|---|
| 0 | `brush: u32` | 브러시 에셋 id(FR-23.1). 그라데이션 또는 이미지 브러시. 등록되지 않은 id는 `ProtocolError`이고 마스크가 없는 것처럼 그립니다 |
| 4 | `repeat: u8` | `Repeat=0, RepeatX=1, RepeatY=2, NoRepeat=3, Space=4, Round=5` (CSS `mask-repeat`) |
| 5 | `size_mode: u8` | `Auto=0, Cover=1, Contain=2, Explicit=3` |
| 6 | 예약 `u16` | 0 |
| 8 | `size_w: f32`, `size_h: f32` | `Explicit`일 때만 쓰는 크기(dp). 0보다 작으면 그 축은 `Auto` |
| 16 | `pos_x: f32`, `pos_y: f32` | 위치(dp), 노드의 왼쪽 위 기준. `mask-position`의 백분율은 Host가 dp로 풀어 보냅니다 |

- 이 24바이트는 CSS `mask-image`, `mask-size`, `mask-position`, `mask-repeat`를 싣습니다. Code-OSS의 `-webkit-mask: url(...) no-repeat 50% 50%`와 `-webkit-mask-size`(cover, contain, 길이)가 이것으로 그려집니다. 백분율 위치는 Host가 상자 크기에서 dp로 풀어 보냅니다. `mask-mode`는 지금 `alpha`입니다. 밝기(`luminance`) 모드, `mask-clip`, `mask-origin`, `mask-composite`, 여러 겹의 마스크는 FR-49.5에서 추적합니다.
- 마스크의 기준 상자는 노드의 크기입니다. `RequiredSize`가 있으면 그 크기입니다.

#### 49.2 그리기

- 노드와 자식을 `graphicsLayer`로 오프스크린에 합성(`CompositingStrategy.Offscreen`)하고, 그 위에 브러시를 `BlendMode.DstIn`으로 그립니다. 브러시의 알파가 0인 곳이 지워집니다. 같은 노드의 `Alpha`, `Clip`, `Transform`과의 순서는 FR-41.1과 FR-42의 수정자 순서를 따릅니다(마스크는 자식과 같은 층 안에서 가장 마지막에 적용됩니다).
- `Cover`, `Contain`, `Repeat` 계열은 이미지 브러시의 크기와 타일 방식으로 풉니다. 그라데이션은 기준 상자 크기에 늘어납니다.
- 오프스크린 층은 마스크가 있는 노드에만 생깁니다. 마스크가 없는 화면은 비용이 없습니다. 마스크가 바뀔 때(브러시 id, 크기, 위치)는 수정자 한 건만 나가고 자식은 다시 구성되지 않습니다(FR-42.5).
- 적중 판정은 마스크를 따르지 않습니다. CSS의 `mask`도 포인터 이벤트를 막지 않기 때문입니다. 알파가 0인 곳도 눌립니다.

#### 49.3 수용 기준

1. 선형 그라데이션(왼쪽 불투명, 오른쪽 투명) 마스크를 건 자식 포함 상자가 오른쪽으로 갈수록 투명해지고, 자식의 그림도 같이 가려집니다. 스크린숏 테스트(fr49_gradient_mask_fades_node_and_children).
2. 이미지 브러시 마스크가 알파 모양대로 상자를 오려 냅니다. `NoRepeat`에서는 이미지 밖이 완전히 투명하고, `Repeat`에서는 타일이 깔립니다(fr49_image_mask_respects_repeat).
3. `Cover`와 `Contain`, `Explicit`이 각각 CSS와 같은 크기로 그려지고, `pos_x`, `pos_y`가 그 자리를 옮깁니다(fr49_mask_size_and_position).
4. 같은 노드의 `Alpha`와 `Clip`(둥근 모서리)과 함께 쓰면 층이 하나로 합성되고, 모서리 밖이 가려집니다(fr49_mask_composes_with_alpha_and_clip).
5. 등록되지 않은 브러시 id는 `ProtocolError`이고 마스크 없이 그려집니다(nfr7_unregistered_mask_brush_is_a_protocol_error).
6. 마스크 값만 바뀐 갱신에서 `Mask` 수정자 한 건만 나가고 자식 노드 갱신은 없습니다(fr49_mask_change_sends_one_modifier).
7. 마스크가 있는 노드의 알파 0 영역이 포인터 이벤트(FR-46)를 받습니다(fr49_mask_does_not_affect_hit_testing).
8. 마스크가 없는 정상 프레임의 할당과 그리기 비용이 마스크 도입 전과 같습니다(NFR-9, 벤치마크 수치를 이 항목에 기록합니다).
9. 인코딩 후 디코딩한 값이 같습니다(fr10_mask_modifier_round_trips, FR-10 기준과 같은 방식).

#### 49.4 비용

수정자 태그 하나(46), 값 24바이트. 렌더러에 오프스크린 층 한 겹(마스크가 있을 때만). 디자인 시스템 규칙은 늘지 않습니다(FR-42와 같이 CSS가 모양을 정합니다).

#### 49.5 남은 마스크 속성 (`Draft`, 이슈 #116)

FR-49의 24바이트 값에 아직 없는 CSS 마스크 속성입니다. 버리지 않고 여기서 추적합니다. 지금 dioxus-compose가 그리는 Code-OSS 화면은 이것들을 쓰지 않습니다.

- `mask-mode: luminance`: 마스크 이미지의 밝기로 오려 냅니다. 값의 예약 `u16`에서 `mode` 칸을 엽니다.
- `mask-clip`, `mask-origin`: 마스크를 놓는 상자(border, padding, content)를 고릅니다.
- `mask-composite`: 여러 겹을 합치는 방법(add, subtract, intersect, exclude)입니다.
- 여러 겹의 마스크: 한 노드에 마스크 여러 장을 겹칩니다. 그때까지는 노드를 감싸는 `AbsoluteBox`로 겹쳐 표현합니다.

수용 기준과 값 배치는 이 항목을 `Agreed`로 올릴 때 정합니다.

### FR-50 `CornerCurve` 수정자: 연속 곡률(스퀴클) 모서리 (`Draft`, 이슈 #294)

요청한 쪽: Ember. 카드, 타일, 입력창, 버튼의 모서리를 연속 곡률(Figma의 모서리 매끄러움 0.6)로 그려야 합니다. 렌더러에는 `ContinuousCornerShape`가 있지만 LiquidGlass와 Cupertino 디자인 시스템만 고르고, 스키마의 `CornerEach`(FR-42.3)는 반지름만 싣습니다. 그래서 앱이 디자인 시스템과 상관없이 모서리의 곡선을 정할 길이 없습니다.

번호: 수정자 `CornerCurve` 30(**제안**). 26은 `Transform`, 27은 `Transform3D`, 28은 `BackgroundBrush`, 29는 `Mask`가 가졌고, 이 글을 쓴 시점(2026-10-25)의 develop과 열린 PR에서 30 이상을 쓰는 곳이 없습니다. 다른 항목이 먼저 가져가면 설계자가 다시 매깁니다. 속성도 명령도 이벤트도 늘지 않습니다.

#### 50.1 값

- 값은 `smoothing: f32` 하나이고 4바이트라 16바이트 칸에 들어갑니다(`k = 0`).
- 범위는 0..=1입니다. 0은 원호이고 지금과 픽셀이 같습니다(`RoundedCornerShape`). 1은 곡선이 가장 길게 퍼진 모양입니다. Figma의 0.6이 Ember가 쓰는 값입니다.
- 범위 밖은 `ProtocolError`가 아니라 **가장 가까운 끝으로 맞춥니다**(음수와 `-inf`는 0, 1보다 큰 값과 `+inf`는 1). `NaN`은 0입니다. 모양 하나가 잘못 그려지는 일로 프로세스를 멈추지 않기 위해서입니다(NFR-7).
- `CornerCurve`가 없는 노드는 0과 같습니다.

#### 50.2 적용 범위

- 디자인 시스템과 상관없습니다. 모든 디자인 시스템에서 같은 노드의 **배경, 테두리, 그림자, 자르기(`Clip`)**가 같은 모양을 씁니다. 네 가지가 서로 다른 모양이면 배경이 테두리 밖으로 삐져나오므로, 렌더러는 노드마다 모양을 한 번 만들어 넷이 함께 씁니다.
- 반지름은 `CornerEach`(FR-42.3) 또는 `Shape`/`corner_radius`가 정하고, `CornerCurve`는 곡선만 바꿉니다. 반지름이 없는 노드(0)에는 아무 일도 하지 않습니다. 디자인 시스템이 이미 연속 모서리를 고르는 노드(LiquidGlass, Cupertino)에서는 `CornerCurve`가 그 디자인 시스템의 값보다 앞서고, 없으면 디자인 시스템의 값을 씁니다. **단, 앱이 반지름을 dp 숫자로 직접 쓴 `Shape`(`corner_radius`)는 어느 디자인 시스템에서도 원호입니다**(이슈 #378, 2026-10-29). 연속 모서리는 같은 반지름이라도 눈으로 재면 절반 정도로 보여(8dp가 5px, 14dp가 8px) 숫자를 쓴 앱이 CSS `border-radius`와 같은 크기를 얻지 못했습니다. 디자인 시스템의 연속 모서리는 역할(`ShapeRole`)로 고른 모서리에만 적용됩니다.
- 앱 작성 API에서는 `Modifier.corner_curve(smoothing)`이 이 수정자로 내려갑니다.

#### 50.3 모양

Figma 모서리 매끄러움의 경로입니다. 모서리 하나는 **세제곱 베지어 3개와 원호 1개**입니다. 반지름 `r`, 매끄러움 `s`일 때 모서리 한쪽 변에서 곡선이 시작하는 거리는 `(1 + s) * r`입니다. **반지름은 짧은 변의 절반이 상한**이고, 그 밖의 이유로는 줄이지 않습니다. `(1 + s) * r`이 짧은 변의 절반을 넘으면 `r`은 그대로 두고 `s`를 들어가는 가장 큰 값 `s' = min(s, 짧은 변 / 2 / r - 1)`로 줄입니다. `r`이 짧은 변의 절반이면 `s'`는 0이고 모서리는 원호 하나입니다. Figma와 iOS가 이렇게 그리고, 앱이 고른 반지름이 눈에 보이는 크기 그대로 남습니다. 반지름이 `짧은 변 / 2 / (1 + s)` 이하인 노드는 곡선이 들어가므로 바뀌지 않습니다. `s = 0`이면 베지어 구간의 길이가 0이 되어 원호 하나만 남습니다. 네 모서리는 각자의 반지름으로 이 규칙을 따로 쓰므로, 줄어든 `s'`도 모서리마다 다를 수 있습니다. 이웃한 두 모서리가 한 변을 나눠 쓰면 `CornerEach`의 CSS 규칙(합이 변을 넘으면 같은 비율로 줄임)을 먼저 적용합니다.

#### 50.4 모든 렌더러가 구현합니다

지원하지 않는 렌더러라는 경우는 **없습니다**. Android, 데스크톱 JVM과 GraalVM, 데스크톱 Kotlin/Native, iOS, 웹의 렌더러가 모두 구현합니다. 모양은 공통 Kotlin 코드(`ContinuousCornerShape`가 있는 파일)에 한 벌만 두고 렌더러마다 따로 쓰지 않습니다. 구현하지 않은 렌더러는 스키마 해시가 같아도 이 수정자를 받으면 `ProtocolError`가 아니라 빌드가 깨지도록 인터프리터의 수정자 분기에 빠짐 없이 넣습니다.

구현에서 정한 것():

- 번호는 수정자 태그 **35**입니다. 30에서 34까지는 다른 항목이 먼저 가졌습니다(31 `MatchParentSize`, 32 `WindowDrag`, 33 `PressFeedback`, 34 `Semantics`).
- 모양은 모든 렌더러가 함께 쓰는 공통 Kotlin 파일(`CornerCurveShape.kt`) 한 곳에만 둡니다. `ContinuousCornerShape`가 있는 파일은 Compose 포크에서 한쪽으로 복사해 오는 파일이라 이 저장소에서 고치지 않습니다.
- 50.3의 원호는 세제곱 베지어 하나로 그립니다(반지름의 0.03% 안). 그래서 모서리 하나는 세제곱 베지어 셋입니다.
- 디자인 시스템의 기본 모서리는 옵트인입니다. `CornerCurve`를 가진 노드만 자기 모양이 없을 때 디자인 시스템의 기본 모서리를 곡선으로 그립니다. `CornerCurve`가 없는 노드는 지금과 같습니다.

#### 50.5 수용 기준

1. 인코딩 후 디코딩한 `CornerCurve { smoothing }`이 같고, 프로토콜 벡터가 Rust와 Kotlin에서 같은 바이트입니다(fr50_corner_curve_round_trips).
2. 범위 밖 값이 0..=1로 맞춰지고 `NaN`은 0입니다(fr50_corner_curve_clamps_out_of_range).
3. 반지름 16dp, 매끄러움 0.6, 100x100dp 상자에서 모서리 경로의 점들이 기준값과 허용 오차 안에서 같습니다. 기준값은 Figma 알고리즘에서 계산해 테스트에 적습니다(fr50_corner_curve_path_matches_reference_points). Kotlin 단위 테스트입니다.
4. 매끄러움 0의 윤곽이 `RoundedCornerShape`와 같습니다(fr50_corner_curve_zero_equals_rounded_corner_shape).
5. 반지름이 짧은 변의 절반보다 크면 줄어들어 경로가 뒤집히거나 겹치지 않습니다(fr50_corner_curve_limits_radius_to_half_the_shorter_side).
6. 한 노드의 배경, 테두리, 그림자, 자르기가 같은 윤곽을 씁니다. 자식을 모서리 밖으로 그리면 잘리고, 테두리 바깥에 배경 픽셀이 없습니다(fr50_corner_curve_shape_is_shared_by_background_border_shadow_clip). 스크린숏 테스트.
7. `CornerEach`와 `Shape`가 정한 반지름 위에 `CornerCurve`를 얹으면 반지름은 그대로이고 곡선만 바뀝니다(fr50_corner_curve_combines_with_corner_each).
8. 같은 노드를 LiquidGlass, Cupertino가 아닌 디자인 시스템에서 그려도 연속 모서리입니다(fr50_corner_curve_applies_in_every_design_system).
9. 값만 바뀐 갱신은 `CornerCurve` 수정자 한 건만 보내고 자식은 다시 구성되지 않습니다(fr50_corner_curve_change_sends_one_modifier).
10. 매끄러움 0인 정상 프레임의 할당과 그리기 비용이 도입 전과 같습니다(NFR-9, 벤치마크 수치를 이 항목에 기록합니다).
11. **사람이 확인해야 합니다.** macOS, Windows, Linux 데스크톱에서 매끄러움 0과 0.6의 카드를 나란히 놓고, 0.6의 모서리가 직선에서 곡선으로 이어지는 곳에 꺾임이 보이지 않는지 눈으로 봅니다. 확인한 날짜와 운영체제를 이 항목에 적습니다.
12. Android, iOS, 웹 렌더러에서 1~9가 같은 결과입니다.
13. 곡선이 들어가지 않으면 반지름은 그대로 두고 매끄러움을 줄입니다. 높이 64px, 반지름 26, 매끄러움 0.6인 노드는 반지름 26으로 그리고 매끄러움은 `32 / 26 - 1`(약 0.23)입니다. 반지름이 짧은 변의 절반이면 매끄러움 0의 원호이고, 반지름이 `짧은 변 / 2 / (1 + s)` 이하인 노드는 바뀌지 않습니다(fr50_corner_curve_keeps_the_radius_and_reduces_smoothing). Kotlin 단위 테스트입니다.

#### 50.6 비용

수정자 태그 하나(30), 값 4바이트. 렌더러의 모양 생성 한 곳. 디자인 시스템 규칙은 늘지 않습니다.

### FR-51 눌림 피드백: 눌린 면이 작아지고 옅게 어두워집니다 (`Agreed`, 이슈 #305)

요청한 쪽: Ember(GAPS-WORKLIST, 이슈 #431의 같은 요청). 근거: 리더 승인, 목업 출처(Ember 목업 `core.js`의 눌림 피드백 블록). 소유자가 목업과 같은 모습이 되도록 toolkit 요구를 리더에게 위임했습니다(2026-10-26).

누를 수 있는 모든 면(FR-55의 `OnClick` 컨테이너, `Clickable` 수정자 노드, toolkit `Button`)은 누르는 동안 Renderer 안에서 작아지고 옅게 어두워집니다. Host에는 아무 일도 가지 않습니다(호버와 눌림은 Host에 이벤트를 보내지 않는다는 FR-55의 규칙 그대로입니다).

#### 51.1 값

지표 값은 Renderer 한 곳에 상수로 둡니다(디자인 시스템이 바꿀 수 있도록).

- 누르는 동안 크기는 0.975배로 줄어듭니다. 시간은 180ms, 곡선은 ease-out입니다.
- 놓으면 1배로 돌아옵니다. 시간은 200ms, 곡선은 `cubic-bezier(.2, 0, 0, 1)`이고 넘치지 않습니다.
- 눌린 모습은 최소 120ms 동안 보입니다. 120ms보다 짧게 눌렀다 놓아도 놓는 움직임은 눌린 지 120ms가 지난 뒤에 시작합니다.
- 덮는 색은 노드의 글자 색(`currentColor`)에 알파 0.07(어두운 테마는 0.10)입니다. 노드의 클립/모양 크기를 따르고(FR-55의 모양 규칙), 노드 크기를 키우지 않습니다.
- 모션 줄이기(FR-41의 `ReducedMotionChanged`가 `On`인 상태)에서는 크기 변화 없이 덮는 색만 나타납니다.
- 키보드로 Enter 또는 Space를 눌러 활성화할 때도 덮는 색이 120ms 동안 나타납니다.

#### 51.2 끄기와 바꾸기

`Modifier::PressFeedback { scale: f32, tint_alpha: f32 }`(수정자 태그는 추가 전용으로 맨 끝에 더합니다). `scale = 1.0`이고 `tint_alpha = 0.0`이면 피드백이 없습니다. 이 수정자가 없는 눌림 면은 51.1의 기본값을 씁니다. 텍스트 입력과 끌기 핸들은 대상이 아닙니다. `Enabled`가 거짓이면 피드백도 꺼집니다.

**눌림 색과 곡선**(이슈 #822, [leader, provisional, 2026-11-19]). `Modifier::press_style(PressStyle)`(수정자 `PressStyle`, 끝에 더하는 새 수정자 태그, `PressFeedback`의 와이어 배치는 그대로). `PressStyle { tint: Option<Paint>, press_easing: Option<[f32; 4]> }`. `tint`가 있으면 덮는 색이 그 색이고 알파는 `PressFeedback`의 `tint_alpha`(없으면 51.1의 값)입니다. 없으면 51.1대로 노드의 글자 색입니다. 잉크 채움 위의 면은 이 `tint`로 밝은 색을 줍니다. `Box`, `Row`, `Column`에 글자 색 속성은 더하지 않습니다. `press_easing`은 누르는 동안의 곡선(51.1의 ease-out)을 `cubic-bezier(x1, y1, x2, y2)`로 바꾸고, 놓는 곡선은 그대로입니다. 수용 기준: `tint`가 `OnPrimary`인 컨테이너를 누르면 눌린 픽셀이 `OnPrimary` 쪽으로 가고(fr51_press_style_tint), `press_easing(.2, 0, 0, 1)`이면 180ms의 중간 지점 크기가 기본 곡선과 다르며 수정자 없는 면은 기본 곡선입니다(fr51_press_style_easing).

`Timing::Spring`은 이 항목의 값에 쓰이지 않습니다(목업이 베지어 곡선입니다). 이슈 #305가 함께 적은 `Timing::Spring { stiffness, damping }`은 별도 요청으로 남기고 이 항목은 베지어 곡선만 다룹니다.

수용 기준:

1. 눌린 `OnClick` 컨테이너와 `Button`의 크기가 180ms 안에 0.975배에 닿고, 놓으면 200ms에 1배로 돌아옵니다. 120ms보다 짧게 눌러도 눌린 모습이 120ms 보입니다.
2. 덮는 색의 알파가 밝은 테마 0.07, 어두운 테마 0.10이고 노드 모양을 따릅니다. 투명한 행에서도 보입니다.
3. 모션 줄이기에서 크기는 변하지 않고 덮는 색만 나타납니다.
4. `PressFeedback`으로 값을 바꾸거나 끌 수 있고, 눌러도 Host로 가는 이벤트가 `Clicked` 하나뿐입니다.
5. `Enabled`가 거짓인 면과 `TextField`는 반응하지 않습니다.

#### 51.3 toolkit의 모든 눌림 면이 같은 층을 씁니다 (`Agreed`, [owner, 2026-12-12], [leader, 2026-12-12])

소유자 보고(2026-12-12, 원문):

> "버튼 꾹 눌렀을 때 나오는 리플 이펙트라던지 그런게 실제 목업처럼 UI 컴포넌트에 딱 들어 맞지 않고 이상하게 네모나게 잡힌다"

원인은 한 가지입니다. 51.1의 눌림 층은 `OnClick` 컨테이너, `Clickable` 노드, `Button`에만 붙어 있고, toolkit이 스스로 그리는 나머지 눌림 면(탭, 드롭다운과 메뉴의 항목, 날짜와 시간 고르개의 칸, 내비게이션 항목, 그려지는 OS 메뉴의 항목, 미디어 조작 단추, 겹쳐 나온 옆 칸의 닫는 면)은 Compose의 `clickable`을 표시 지정 없이 부릅니다. 그러면 Compose foundation의 기본 표시가 그려지는데, 그것은 노드의 모양을 모르는 네모난 검은 막입니다.

- **Renderer 안에서 눌리는 면은 전부 51.1의 눌림 층 하나로 그립니다.** 위에 적은 면이 모두 대상이고, 앞으로 더해지는 toolkit 위젯의 눌림 면도 같습니다. 51.2대로 텍스트 입력과 끌기 핸들은 대상이 아닙니다.
- **눌림 표시는 그 면의 모양에 잘립니다.** 모양은 면이 그려지는 모양 그대로입니다(FR-55의 모양 규칙, 디자인 시스템이 정한 항목의 모서리). 둥근 항목 위의 표시가 네모로 나오지 않습니다.
- **Compose의 기본 표시는 어디에도 그려지지 않습니다.** Renderer의 `clickable`, `selectable`, `toggleable`, `triStateToggleable`, `combinedClickable` 호출은 전부 표시를 스스로 끕니다. toolkit이 그리는 눌림 면은 표시를 끄고 눌림 층을 붙이는 한 함수(`pressSurface`)를 거칩니다.
- 자기 눌림 모습을 디자인 시스템이 따로 정하는 컨트롤(체크박스, 라디오 단추, 스위치, 칩, 떠 있는 동작 단추, 창 단추)은 지금처럼 `ComponentRules`의 답대로 그립니다(15.2.4의 `controls()`). 이들도 기본 표시는 끕니다.
- 눌려도 Host로 가는 것이 달라지지 않습니다. 와이어와 스키마 해시는 움직이지 않습니다.

#### 51.4 눌림의 모습은 디자인 시스템이 정합니다 (`Agreed`, [leader, 2026-12-12])

FR-14.2는 Material 3 버튼이 리플을 낸다고 적고 51.1은 모든 시스템에 같은 값을 적었습니다. 둘을 하나로 맞춥니다. `ComponentRules`에 `press()` 하나를 더하고, 눌림 층은 그 답대로 그립니다.

- **Material 3는 리플입니다.** 누른 자리에서 시작해 면의 모양에 잘린 채 퍼집니다.
  - 색은 51.1과 같은 노드의 글자 색이고 알파는 0.10입니다.
  - 원의 반지름은 면의 긴 변의 0.3배에서 시작해 면을 다 덮는 크기(면의 대각선의 절반)까지 225ms에 걸쳐 커지고, 그동안 원의 중심은 누른 자리에서 면의 가운데로 옮겨 갑니다. 나타나는 데 75ms, 놓은 뒤 사라지는 데 150ms입니다.
  - 51.1의 최소 120ms는 그대로입니다. 짧게 눌렀다 놓아도 리플은 120ms가 지난 뒤에 사라지기 시작합니다.
  - 크기는 줄어들지 않습니다.
  - 키보드로 활성화하면 면의 가운데에서 시작합니다.
  - 모션 줄이기에서는 퍼지지 않고 같은 알파의 막이 면 전체에 나타났다 사라집니다.
- **나머지 여섯 시스템은 51.1입니다.** Cupertino와 Liquid Glass의 하이라이트, Fluent, GNOME, Breeze, Deepin의 눌림이 지금 그 값으로 그려지고, 이 항목이 그것을 바꾸지 않습니다. 시스템이 달리 답하고 싶으면 `press()`의 답을 바꾸면 되고 위젯 코드는 그대로입니다.
- **Host가 말한 값이 이깁니다.** `PressFeedback`이나 `PressStyle`이 붙은 면은 어느 시스템에서나 그 수정자가 말한 크기와 덮는 색으로 그려지고 리플은 나오지 않습니다(51.2). 목업의 눌림을 그대로 내는 애플리케이션이 Material 3 위에서도 같은 모습을 얻습니다.
- 값은 `ComponentRules` 한 곳에 있습니다. Host가 리플을 켜고 끄는 속성은 두지 않습니다(FR-14.1).

51.3과 51.4의 수용 기준:

6. Renderer 소스에 표시를 끄지 않은 `clickable`, `selectable`, `toggleable`, `triStateToggleable`, `combinedClickable` 호출이 없습니다(`scripts/tests/fr51-press-surfaces.test.sh`).
7. 모서리가 둥근 탭, 드롭다운 항목, 메뉴 항목, 날짜 칸, 내비게이션 항목을 누른 채로 그린 그림에서 모서리 바깥의 픽셀이 누르기 전과 같습니다. 일곱 시스템 모두에서 성립합니다(`fr51_press_feedback_stays_inside_the_shape`).
8. Material 3에서 면의 왼쪽 끝을 누르고 40ms 뒤에 그린 그림은 누른 자리 쪽이 덮이고 반대쪽 끝은 누르기 전과 같습니다. 225ms 뒤에는 면 전체가 덮이고 크기는 1배 그대로입니다(`fr51_material_press_is_a_ripple_from_the_touch_point`).
9. 나머지 여섯 시스템에서 같은 면은 기준 1과 2대로 작아지고 덮입니다(`fr51_other_systems_keep_scale_and_tint`).
10. Material 3에서 `PressFeedback { scale: 0.9, tint_alpha: 0.0 }`을 단 면은 0.9배로 줄어들고 리플이 없습니다(`fr51_press_feedback_overrides_the_ripple`).
11. 모션 줄이기에서 Material 3의 면은 누른 뒤 첫 그림부터 면 전체가 같은 알파로 덮입니다(`fr51_ripple_does_not_spread_under_reduced_motion`).
12. 화면 확인(수동): Ember의 화면에서 버튼, 탭, 메뉴 항목, 목록 행을 길게 눌러 눌림 표시가 모양 안에 머무는지 봅니다. 앞뒤 캡처를 PR에 붙입니다.

### FR-98 떠서 그려지는 면은 움직이며 나타나고 사라집니다 (`Agreed`, [owner, 2026-12-12], [leader, 2026-12-12])

소유자 보고(2026-12-12, 원문):

> "팝업같은거 뜰 때 네이티브 앱들처럼 자연스러운 애니메이션으로 뜨지를 않고 그냥 갑자기 등장해."

toolkit이 다른 내용 위에 띄워 그리는 면은 전부 Compose의 `Popup`에 내용을 그대로 넣고, 열릴 때와 닫힐 때 아무것도 재생하지 않습니다. 15.3은 여는 애니메이션이 Renderer의 일이라고만 적었고(D5) 무엇을 재생하는지는 적지 않았습니다. 이 항목이 그것입니다.

대상은 `Dialog`, `Menu`의 팝업, 드롭다운의 목록, `Popover`, `Sheet`, 날짜와 시간 고르개의 팝업, `Tooltip`, 그려지는 OS 메뉴입니다. 앞으로 더해지는 떠 있는 면도 같습니다.

#### 98.1 값

값은 디자인 시스템의 것입니다. `ComponentRules`에 `overlayMotion(kind)` 하나를 더하고, 길이와 곡선은 FR-24의 모션 역할로 답합니다. 그래서 일곱 시스템이 같은 종류에 서로 다른 길이로 답합니다. 재정의하지 않은 시스템은 아래 기본값을 씁니다.

| 종류 | 나타날 때 | 사라질 때 |
| --- | --- | --- |
| 붙어 열리는 면(`Menu`, 드롭다운, `Popover`, 고르개, 그려지는 OS 메뉴) | 불투명도 0에서 1, 크기 0.92배에서 1배. 크기의 기준점은 면이 앵커에 닿는 쪽의 모서리입니다. 역할 `Quick` | 불투명도 1에서 0, 크기 1배에서 0.96배. 역할 `Quick` |
| `Dialog` | 스크림 불투명도 0에서 디자인 시스템의 값, 내용은 불투명도 0에서 1과 크기 0.92배에서 1배(기준점은 가운데). 역할 `Standard` | 같은 값을 거꾸로. 역할 `Quick` |
| `Sheet` | 붙어 있는 가장자리 바깥에서 자기 크기만큼 미끄러져 들어오고 스크림이 함께 나타납니다. 역할 `Emphasized` | 같은 길을 거꾸로. 역할 `Standard` |
| `Tooltip` | 불투명도만. 역할 `Quick` | 불투명도만. 역할 `Quick` |

- 열리는 첫 프레임에 면은 시작 값으로 그려집니다. 다 그려진 모습이 한 프레임 먼저 보이지 않습니다.
- 면의 자리와 크기는 처음부터 끝난 모습의 것입니다. 움직임은 그리기에만 적용되고 레이아웃과 `Popover`의 자리 계산(FR-77)은 달라지지 않습니다.
- **모션 줄이기에서는 불투명도만 바뀝니다.** 크기와 자리는 움직이지 않습니다. 길이는 `Quick`입니다. FR-24는 모션 감소에서 역할을 `Instant`로 읽지만, 떠 있는 면이 한 프레임에 나타나는 것이 바로 이 항목이 고치는 문제이므로 여기서는 불투명도의 전환을 남깁니다.

#### 98.2 사라지는 동안

닫는 것은 둘 중 하나입니다. Renderer가 스스로 닫거나(바깥을 누름, Esc, 항목 선택), Host가 닫습니다(열림 속성을 내리거나 노드를 지움).

- **지워진 면은 사라지는 움직임이 끝날 때까지 그려집니다.** Host가 노드를 지운 배치가 적용되면 노드와 그 자식은 그 자리에서 노드 표를 떠납니다. Renderer는 그 면을 마지막으로 그린 그림을 쥐고 있다가 98.1의 값으로 사라지게 한 뒤 놓습니다. 그림은 그동안 바뀌지 않습니다.
- Host는 기다리지 않습니다. 사라지는 면은 Host의 것이 아니고, 같은 노드 id를 바로 다시 써도 됩니다. Host로 가는 이벤트의 때와 수는 이 항목 전과 같습니다(해제를 알리는 `Clicked`는 닫히는 순간 한 번).
- **사라지는 면은 입력을 받지 않습니다.** 포인터와 키가 그 아래의 내용으로 바로 가고, 포커스는 닫히는 순간에 돌아가며, 접근성 트리에서는 닫히는 순간에 빠집니다. 스크림이 사라지는 동안에도 그 아래를 누를 수 있습니다.
- 사라지는 도중에 같은 노드가 다시 열리면 지금 값에서 열린 모습으로 돌아갑니다. 처음부터 다시 시작하지 않습니다.
- 창이 닫히면 사라지는 면도 그 자리에서 끝납니다.
- 와이어와 스키마 해시는 움직이지 않습니다. 열리고 닫히는 동안 프레임마다 Host를 부르지 않습니다(D5). 정상 상태 할당이 없고, 사라지는 면 하나가 그리는 층 하나를 그 움직임 동안만 씁니다.

수용 기준:

1. 대상 면 각각이 열린 뒤 첫 그림에서 98.1의 시작 값이고(불투명도 0, 붙어 열리는 면과 `Dialog`는 0.92배), 역할의 길이가 지나면 끝난 모습입니다(`fr98_overlay_enters_from_its_start_values`).
2. `Sheet`는 첫 그림에서 붙은 가장자리 바깥에 있고 끝나면 제자리입니다(`fr98_sheet_slides_in_from_its_edge`).
3. Host가 열려 있는 면의 노드를 지우면, 다음 그림에 그 면이 아직 보이고 역할의 길이가 지나면 보이지 않습니다. 그 사이에 `ProtocolError`가 없습니다(`fr98_removed_overlay_is_drawn_until_its_exit_ends`).
4. 사라지는 동안 그 면의 자리를 누르면 아래에 있는 노드의 `Clicked`가 오고, 포커스는 닫힌 순간에 이미 돌아가 있습니다(`fr98_leaving_overlay_takes_no_input`).
5. 모션 줄이기에서 대상 면 각각의 크기와 자리는 첫 그림부터 끝난 모습이고 불투명도만 `Quick`의 길이에 걸쳐 바뀝니다(`fr98_reduced_motion_changes_opacity_only`).
6. 사라지는 도중에 다시 열면 불투명도가 그 값에서 올라가고 0으로 떨어지지 않습니다(`fr98_reopened_overlay_turns_back`).
7. 일곱 시스템에서 기준 1과 3이 성립하고, 붙어 열리는 면이 다 나타나는 시각은 시스템의 `Quick` 길이와 같습니다(`fr98_each_design_system_answers_overlay_motion`).
8. 닫히는 면이 Host로 보내는 이벤트가 이 항목 전과 같은 때에 같은 수로 갑니다(`fr98_dismissal_events_do_not_wait_for_the_exit`).
9. 화면 확인(수동): Ember의 화면에서 메뉴, 드롭다운, `Popover`, `Dialog`, `Sheet`를 열고 닫아 같은 OS의 네이티브 앱과 나란히 봅니다. 화면 녹화를 PR에 붙입니다.

### FR-53 한 프로세스의 여러 창 (`Agreed`, 소유자 승인 2026-10-26, 이슈 #355, #931)

> **1.0 작업(소유자, 2026-11-21).** Android, iOS, iPadOS의 여러 창(53.9)은 1.0에 들어갑니다. iOS/iPadOS(`IosWindowBackend`)와 Android(`AndroidWindowBackend`) 백엔드가 구현되었습니다(이슈 #931).

소유자 지시(2026-10-26, 원문):

> "여러 창을 띄우는 기능 >> 내가 저번에 electron 처럼 IDE 탭 떼서 새 창 만드는거도 가능해야 한다고 말했잖아. 니가 스펙으로 안만들어놨나보지. 여러 창을 띄우는 기능 추가해."

같은 날 범위를 모바일까지 넓혔습니다(원문):

> "compose-rust에 여러 창 띄우기 할 때 모바일도 해줘야해. 안드로이드는 액티비티 하나 더 추가하는걸로 생각하면 되겠지?"

지금 compose-rust 애플리케이션은 창을 하나만 가집니다. `launch`가 창 설정 하나(FR-19.3의 `SetWindow`)를 들고 렌더러 루프를 한 번 돌리고, Host와 노드 표와 창 크기, 확대 배율이 모두 프로세스에 하나씩입니다. Ember의 FR-B2(IDE 탭을 끌어 새 창으로 떼어 내기)는 Electron처럼 **한 프로세스 안에서 같은 앱의 창 여러 개가 상태를 나눠 가지는 것**을 전제로 하고, 그 바닥이 여기에 없습니다. 이 항목이 그 바닥이고, 데스크톱 세 플랫폼과 Android, iOS, iPadOS에 같은 Rust API로 적용됩니다. 창 하나가 데스크톱에서는 플랫폼 창, Android에서는 Activity, iOS와 iPadOS에서는 `UIScene`입니다(53.9). 근거와 버린 대안은 INTENT D23에 있습니다.

#### 53.1 창은 노드입니다

- **새 위젯 `Window`를 둡니다.** 루트의 자식으로 `Window` 노드를 넣으면 Renderer가 플랫폼 창 하나를 열고, 그 노드의 자식을 그 창의 내용으로 그립니다. 노드를 지우면 창이 닫힙니다. 창을 여닫는 일은 다른 노드를 넣고 빼는 일과 같은 Mutation이고, 경계 함수는 하나도 늘지 않습니다(PR-2 그대로).
- Compose Desktop의 `application { Window { } }`와 같은 모양입니다. 창 여러 개가 **하나의 composition, 하나의 Host, 하나의 노드 표**에 있으므로, 한 창의 핸들러가 쓴 상태를 다른 창이 읽으면 그 창도 같은 배치에서 바뀝니다. 창 사이에 메시지를 주고받는 장치가 따로 없습니다.
- `Window` 노드는 루트의 자식으로만 둘 수 있습니다. 다른 자리에 넣으면 `ProtocolError`입니다(NFR-7). 창 안의 창(소유된 창, 도구 창)은 53.12의 열린 질문입니다.
- 노드 id는 지금처럼 Host가 발급하고 세션 안에서 고유합니다. 창이 여럿이어도 id 공간은 하나라서, 노드 이벤트는 창 번호 없이도 어느 창의 것인지 정해집니다.

#### 53.2 한 창짜리 애플리케이션은 그대로입니다

- 실행 방식이 둘입니다. **한 창 방식**은 지금의 `launch(app)`이고, 루트의 내용이 `SetWindow` 설정으로 연 창 하나에 그려집니다. **여러 창 방식**은 `LaunchBuilder::windows()`로 켜고, 루트의 자식이 모두 `Window` 노드입니다.
- 방식은 `SetWindow` 레코드가 나릅니다(53.10). 한 창 방식에서 `SetWindow`의 바이트는 지금과 같고, 그 앱이 보내는 배치도 지금과 바이트 단위로 같습니다. 소스 호환이고 와이어 호환입니다.
- 한 창 방식의 창이 내는 창 이벤트는 지금처럼 `node_id = 0`입니다. 여러 창 방식에서는 그 자리에 `Window` 노드의 id가 들어갑니다(53.4).

#### 53.3 창마다 정하는 것

`Window` 노드의 속성입니다. FR-19.3이 앱 하나에 대해 정하던 것을 창마다 정합니다.

- `Title`(문자열), `Size`(폭, 높이, dp), `MinSize`, `Resizable`, `Chrome`(FR-19.3, FR-19.9의 `Modern`, `System`, `FullSize`), `TitleBar`(FR-19.7), `Icon`(FR-16의 에셋 id, 0이면 앱의 아이콘). macOS에서는 앱 전체에 하나의 Dock 아이콘만 적용하며 창별 `Icon`은 무시합니다.
- `Position`(x, y, 화면 dp). 없으면 플랫폼이 놓습니다(macOS의 계단식 배치, Windows의 `CW_USEDEFAULT`, X11 창 관리자). 원점은 주 화면의 왼쪽 위이고 아래가 양수입니다. macOS의 아래 왼쪽 원점은 Renderer가 바꿉니다. 값을 바꾸면 창이 그 자리로 옮겨 갑니다(53.8).
- `RestoreKey`(문자열). 앱이 그 창에 붙이는 안정된 이름입니다(예: 작업 공간 경로와 창 번호). 노드 id는 세션 안에서만 고유하므로, 프로세스가 다시 시작된 뒤 시스템이 되살리는 창(Android의 최근 작업, iOS의 장면 세션)이나 시스템이 새로 만든 창(53.7.1)이 어느 창인지는 이 이름으로 맞춥니다. 데스크톱에서는 쓰지 않아도 됩니다.
- 모바일에서 `Position`, `Size`, `MinSize`, `Resizable`, `Chrome`, `TitleBar`는 시스템이 정하는 것이라 무시합니다. 예외로 Android의 자유 형태 창과 데스크톱 창 모드에서는 `Position`과 `Size`가 처음 열 때의 크기(`ActivityOptions.setLaunchBounds`)로 쓰이고, 그 뒤의 변경은 무시합니다. `Title`은 Android의 최근 작업 항목(`setTaskDescription`)과 iPadOS의 장면 제목(`UIScene.title`)이 됩니다.
- `ZoomLevel`(FR-43). 확대는 창마다입니다. VS Code와 Electron이 창마다 확대하는 것과 같습니다. 저장은 FR-43대로 앱마다 하나이고, 새 창은 마지막으로 저장된 수준에서 시작합니다.
- **테마 덮어쓰기.** 앱 전체의 테마는 지금처럼 `SetTheme`이고, 창 하나만 다른 디자인 시스템이나 색 구성표를 쓰려면 그 창에 대한 테마 레코드(53.10의 `SetWindowTheme`)를 보냅니다. 덮어쓰지 않은 창은 앱의 테마를 따릅니다.
- 창의 내용 안전 영역(FR-19.2, FR-19.9의 `WindowSafeArea`)과 크기 클래스(FR-20)는 창마다 따로 계산됩니다.

#### 53.4 창이 알리는 것

창에 관한 이벤트는 그 창의 `Window` 노드에게 옵니다. 핸들러가 등록된 것만 경계를 건넙니다(FR-45와 같은 규칙).

| 이벤트 | 뜻 | 페이로드 |
|---|---|---|
| `WindowCloseRequested` | 사용자가 닫기 버튼, `⌘W`/`Alt+F4`, 창 메뉴로 닫으려 함 | 없음 |
| `WindowFocusChanged` | 창이 키 창(포커스를 받는 창)이 되거나 그 자리를 잃음 | `focused: u32`(0, 1) |
| `WindowMoved` | 창의 바깥 틀이 옮겨지거나 크기가 바뀜. 프레임당 한 번으로 합침 | `x, y, width, height: f32`(화면 dp) |
| `WindowDrag` | 끌어내기 중인 창의 움직임과 끝(53.7) | 53.7 |
| `WindowDragOver` | 끌리는 창이 다른 창의 구독 노드 위를 지남(53.7) | 53.7 |
| `WindowClosed` | 시스템이 앱에게 묻지 않고 창을 없앰(모바일의 최근 작업에서 밀어 닫기, iPadOS 앱 전환기에서 닫기) | 없음 |

루트(`node_id = 0`)에 오는 앱 수준 이벤트가 둘 있습니다. `WindowRequested`는 시스템이나 사용자가 앱의 창을 새로 만들었고 Renderer가 그것을 아직 어떤 `Window` 노드에도 잇지 못했을 때 옵니다(53.7.1, 프로세스가 다시 시작된 뒤 되살아난 창, iPadOS의 "새 창" 메뉴). 페이로드는 `RestoreKey` 문자열(새 창이면 빈 문자열)과 요청 번호 `request: u32`입니다. 앱은 같은 배치에서 그 `RestoreKey`를 가진 `Window` 노드를 넣고, Renderer는 그 노드를 기다리던 창에 잇습니다. 앱이 그 배치에서 넣지 않으면 Renderer는 그 창을 닫습니다. `ApplicationReopen`은 53.6에 있습니다.

- **닫기는 앱이 정합니다.** `WindowCloseRequested`만으로는 창이 닫히지 않고, 앱이 그 `Window` 노드를 지울 때 닫힙니다. Compose Desktop의 `onCloseRequest`와 같습니다. 저장하지 않은 파일을 묻는 대화 상자가 이 자리에서 나옵니다. Rust API는 이 핸들러를 필수 인자로 받으므로, 핸들러가 없는 `Window`는 compose-rust와 dioxus-compose가 만들지 않습니다. 와이어에서 핸들러가 없는 `Window`가 오면 Renderer는 닫기 요청을 무시하고 창을 둡니다.
- **시스템이 닫은 창.** `WindowClosed`가 오면 창은 이미 없습니다. 앱은 그 `Window` 노드를 지우고, 지우기 전까지 그 하위에 대한 Mutation은 Renderer가 노드 표에만 적용하고 그리지 않습니다. 모바일에서 사용자가 뒤로 가기로 첫 창이 아닌 창을 떠나려 할 때는 `WindowCloseRequested`가 옵니다(Android의 `OnBackPressedCallback`). 일시적으로 그려지지 않는 것은 닫힌 것이 아닙니다. iOS의 장면 연결 끊김(`sceneDidDisconnect`)과 Android의 Activity 재생성(설정 변경)에서는 `Window` 노드와 그 하위의 상태가 그대로 남고, 다시 이어진 장면이나 새 Activity가 같은 노드를 그립니다(53.9).
- **기존의 창 이벤트는 창을 밝힙니다.** `WindowSizeChanged`(FR-20), `ZoomChanged`(FR-43), `DensityChanged`(FR-43.1)는 지금 `node_id = 0`으로 옵니다. 여러 창 방식에서는 그 이벤트를 낸 창의 `Window` 노드 id가 그 자리에 들어갑니다. 레코드의 모양은 바뀌지 않습니다. `ColorSchemeChanged`(FR-44)와 `ReducedMotionChanged`(FR-41.2)는 시스템의 것이라 창과 무관하게 `node_id = 0`으로 한 번만 옵니다.
- **Host API는 자기가 있는 창을 읽습니다.** `use_window_size()`(FR-20.6)와 확대 배율을 읽는 훅은 그것을 부른 composable이 들어 있는 창의 값을 돌려줍니다. 한 창 방식에서는 지금과 같습니다. 그 composable이 어느 창에 있는지는 `current_window()`가 `Window` 노드의 핸들로 돌려줍니다.
- **포커스 요청은 명령입니다.** 창을 앞으로 가져오고 키 창으로 만드는 일은 상태가 아니라 한 번 일어나는 일이므로 속성이 아니라 레코드(53.10의 `FocusWindow`)입니다. 플랫폼이 포커스 가로채기를 막으면(Windows의 전경 잠금, 일부 X11 창 관리자) 창은 작업 표시줄에서 깜박이는 것으로 그치고, 그때 `WindowFocusChanged`는 오지 않습니다.

#### 53.4.1 메시지가 뜨는 창 (`Agreed`, 이슈 #1129, [leader, 2026-11-30])

일시 메시지(FR-21.4)는 창을 말하지 않았습니다. 여러 창 방식에서 둘째 창의 핸들러가 띄운 메시지가 첫째 창에 뜨거나, 모든 창이 하나의 줄을 나눠 그렸습니다. 사용자가 보고 있는 창이 아니라 엉뚱한 창이 대답합니다.

- **`ShowMessage`가 창을 싣습니다.** 레코드 끝에 `window_id: u32`를 더합니다(FR-21.4의 44바이트 레코드). 새 태그는 없습니다. 값은 메시지를 띄울 `Window` 노드의 id이고, 0은 주 창입니다.
- **칸은 늘 있습니다.** 한 창 방식의 앱도 그 칸에 0을 씁니다. 그래서 한 창 앱의 `ShowMessage`는 앞의 40바이트가 이 변경 전과 같고, 레코드 길이와 끝의 0 네 바이트만 다릅니다. 이 항목에서 "그대로"는 바이트가 아니라 뜻이 같다는 말입니다(같은 창, 같은 줄, 같은 자리). 칸을 선택으로 두면 길이가 둘인 레코드를 양쪽이 모두 읽어야 하고, `WindowSizeChanged`가 `safe_area_bottom`을 더할 때처럼 늘 있는 칸이 더 단순합니다. 레코드가 바뀌므로 스키마 해시가 움직이고 `mutations.bin` 벡터를 다시 만듭니다.
- **Rust API.** `Message::show()`는 `windows::current_window()`의 창을 씁니다. 구성 중이면 그 composable이 있는 창, 핸들러 안이면 그 핸들러의 노드가 있는 창, 어느 창 밖이면(한 창 방식은 늘) 0입니다. 그 밖에서 띄우는 코드(워커의 결과를 받아 나중에 띄우는 코드)는 미리 잡아 둔 창으로 `Message::show_in(window: WindowHandle)`을 부릅니다. `show_message(text)`는 `Message::new(text).show()`와 같습니다.
- **주 창.** 0은 한 창 방식에서는 그 창 하나이고, 여러 창 방식에서는 루트의 첫 `Window` 노드입니다.
- **줄은 창마다 있습니다.** FR-21.4의 "한 번에 하나, 차례대로, 8개까지"는 창 하나에 대한 규칙입니다. 둘째 창의 메시지가 첫째 창의 메시지 뒤에서 기다리지 않고, 한 창의 메시지가 다른 창에 그려지지 않습니다.
- **없는 창.** `window_id`가 지금 있는 `Window` 노드가 아니면(이미 닫힌 창, 창이 아닌 노드) Renderer는 그 메시지를 주 창의 줄에 넣습니다. 오류로 보고하지 않습니다. 워커가 결과를 들고 돌아왔을 때 창이 먼저 닫혔다면, 그 결과를 아무 데도 말하지 않는 것보다 남은 창에서 말하는 쪽이 낫기 때문입니다. 주 창도 없으면(여러 창 방식에서 창이 하나도 없음) 그 메시지는 버립니다. 창이 닫히면 그 창의 줄에서 기다리던 메시지도 함께 버립니다. 그 창의 화면에 대한 대답이기 때문입니다.

수용 기준:

1. 여러 창 방식에서 둘째 창의 핸들러가 `Message::show()`를 부르면 나가는 `ShowMessage`의 `window_id`가 둘째 창의 `Window` 노드 id입니다(fr53_message_goes_to_the_window_that_showed_it). Renderer에서 그 메시지는 둘째 창에만 그려지고 첫째 창의 줄은 비어 있습니다.
2. 창 밖에서 `Message::show_in(window)`로 띄운 메시지가 그 창의 id를 싣습니다(fr53_message_from_a_worker_names_its_window).
3. 한 창 방식의 앱이 띄운 `ShowMessage`의 앞 40바이트가 이 변경 전과 같고 `window_id`는 0이며, Renderer에서 이 변경 전과 같은 창, 같은 자리에 그려집니다(fr53_message_in_a_single_window_app_is_unchanged).
4. 닫힌 창의 id를 실은 메시지는 주 창에 그려지고 오류가 보고되지 않습니다(fr53_message_for_a_closed_window_falls_back_to_the_main_window).
5. 44바이트 레코드가 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(PR-4 벡터, FR-21.7의 7번).

#### 53.5 상태와 스레드

- 창이 몇 개든 UI 스레드는 하나이고 Host도 하나입니다(PR-1, PR-3). 창마다 스레드나 Host를 두지 않습니다.
- `request_frame`은 창 수와 무관하게 다음 프레임에 `render_frame` 한 번으로 합쳐집니다(PR-3). Renderer는 창마다 그리기 시점이 달라도(모니터마다 주사율이 다른 경우) Host에게는 프레임당 한 번만 묻고, 돌아온 배치를 모든 창에 한 스냅샷으로 적용합니다(PR-2). 한 창에만 반영되고 다른 창에는 아직 반영되지 않은 중간 상태가 그려지지 않습니다.
- 가려지거나 최소화된 창이 있어도 다른 창의 프레임 클록이 돌면 그 클록이 요청을 처리합니다. 모든 창의 클록이 멈춰 있을 때만 PR-3의 직접 호출 규칙이 적용됩니다.
- 창을 닫아도 그 창에서 쓰던 상태는 앱의 것이라 남습니다. 탭 하나를 다른 창으로 옮기는 일은 앱이 탭 모델을 옮기고 노드를 다시 만드는 일이며, 편집기의 커서와 스크롤처럼 Renderer에 있는 UI 로컬 상태(D5)는 앱이 옮길 값으로 다시 넣어야 합니다. 노드를 창 사이로 옮기는 `Move`는 `ProtocolError`입니다. Compose의 composition은 창(장면)마다 따로 있고, 한 장면의 노드를 다른 장면으로 옮기는 공개 API가 없기 때문입니다.

#### 53.5.1 Host가 답하는 콜백의 맥락

- Renderer가 나중에 답하는 콜백(`clipboard::read_text`, 파일 대화상자, 저장소와 파일의 `IoAnswer` 답, 창 요청, 애니메이션 순간, 메시지 동작)은 등록된 맥락을 기억합니다. 답이 오면 그 맥락에서 실행하고, 그때 우연히 현재인 트리에서 실행하지 않습니다. UI 트리를 여럿 가진 런타임(창마다 트리가 하나인 편집기)에서 둘째 창의 클립보드 답이 첫째 창의 트리에서 돌면, 그 안의 `current_window()`가 다른 창을 가리키기 때문입니다.
- 이음매는 `pub trait CallbackContext { fn enter(&self, f: &mut dyn FnMut()); }`와 `pub fn set_callback_context(capture: fn() -> Option<Box<dyn CallbackContext>>)`입니다. UI 트리를 여럿 가진 런타임이 UI 스레드에서 `capture`를 한 번 설치합니다. compose-rust는 콜백을 저장할 때 그것을 부르고, 결과를 콜백과 함께 둡니다. 답이 오면 `run_in_context` 다음에 콜백을 `context.enter(...)` 안에서 실행합니다. 맥락이 사라진 `enter`는 `f`를 부르지 않습니다. 그 콜백은 버려지고 다른 트리에서 실행되지 않습니다.
- 설치된 훅이 없거나 `capture`가 `None`을 돌려주면 전달은 지금과 정확히 같습니다. 같은 바이트, 같은 순서입니다.
- 비용은 등록마다 호출 한 번과 할당 많아야 한 번입니다. 등록은 프레임 경로에 있지 않고, 전달에는 간접 호출 하나가 더해집니다. 와이어 변경도 스키마 변경도 없습니다.
- 수용 기준:
  1. 가짜 맥락 A에서 등록하고 B가 현재일 때 답한 `read_text`가 A 안에서 실행됩니다(fr53_callback_runs_in_the_context_that_registered_it).
  2. 훅이 없으면 전달이 바뀌지 않습니다(fr53_callbacks_without_a_context_hook_run_as_before).
  3. 맥락이 사라진 콜백은 실행되지 않습니다(fr53_callback_whose_context_is_gone_is_dropped).
  4. 종류마다 하나씩, 파일 대화상자 답, `IoAnswer`, 창 요청, 애니메이션 순간, 메시지 동작에서도 같습니다(fr53_every_host_answered_callback_keeps_its_context).

#### 53.6 마지막 창이 닫힐 때

- `LaunchBuilder::on_last_window_closed(LastWindowClosed)`로 정합니다. `Exit`이면 마지막 `Window` 노드가 지워진 배치를 적용한 뒤 렌더러 루프가 끝나고 `launch`는 상태 0으로 프로세스를 끝냅니다. `KeepRunning`이면 창 없이 루프가 계속 돕니다.
- 기본값은 macOS에서 `KeepRunning`, Windows와 Linux에서 `Exit`입니다. 각 플랫폼의 관례입니다. macOS에서는 Dock 아이콘과 앱 메뉴가 남고, 창이 없을 때 Dock 아이콘을 누르면 루트에 `ApplicationReopen` 이벤트가 옵니다(`applicationShouldHandleReopen`). 앱은 그 자리에서 새 `Window`를 넣습니다.
- 한 창 방식은 지금처럼 창을 닫으면 끝납니다.
- 모바일에서는 프로세스의 수명을 시스템이 정하므로 이 설정을 무시합니다. 마지막 창이 닫혀도 Renderer는 프로세스를 끝내지 않습니다.
- `KeepRunning`인데 창이 하나도 없고 Dock도 없는 플랫폼(Windows, Linux)에서는 앱이 다시 창을 열 길을 가지고 있어야 합니다(트레이, 다른 프로세스의 요청). 그런 길이 없는 앱이 이 값을 고르면 다시 열 수 없는 프로세스가 남으므로, 디버그 빌드에서 시작할 때 한 번 경고합니다.
- **종료 요청.** 사용자나 시스템이 앱을 끝내라고 하면(macOS의 Dock 종료, 로그아웃과 시스템 종료, 앱 메뉴의 종료와 ⌘Q) 렌더러는 프로세스를 그 자리에서 끝내지 않고 루프를 끝냅니다. `run`이 0을 반환하고, 앱이 창 루프 뒤에 둔 마무리가 돕니다. `LastWindowClosed`의 값과 관계없습니다. [leader 승인] (darkpyonix leader, 2026-12-26, #1308)
- 종료 요청은 창마다 `WindowCloseRequested`를 보내지 않으며 앱이 막을 수 없습니다. 열려 있던 창은 다시 열기 키로 기억됩니다(53.2). 대화상자가 열려 있어도 같습니다. 저장하지 않은 것은 앱이 마무리에서 보관합니다.
- 로그아웃 중의 종료 요청을 취소로 답하지 않습니다. 취소로 답하면 로그아웃이 멈춥니다.
- macOS의 앱 메뉴에는 "<앱 이름> 가리기"(⌘H)와 "<앱 이름> 종료"(⌘Q)가 있습니다. 두 macOS 경로(Kotlin/Native, GraalVM)가 같습니다. 창과 메뉴 코드는 포크에 둡니다.
- 한 창 방식에서도 같습니다.

#### 53.7 탭을 끌어 새 창으로 떼어 내기

Electron 앱(VS Code)과 브라우저가 하는 일입니다. 탭을 잡고 창 밖으로 끌면 그 자리에 새 창이 생기고, 버튼을 놓을 때까지 새 창이 포인터를 따라옵니다. 다른 창의 탭 줄에 놓으면 그 창으로 합쳐집니다.

- **떼어 낼지는 Host가 정합니다.** 탭 노드는 FR-46의 `Down`, `Move`를 구독하고 암묵적 캡처(46.4)로 창 밖에서도 `Move`를 받습니다. 끈 거리나 방향으로 떼어 낼 때가 되었다고 판단하면, Host는 같은 배치에서 원래 창의 탭을 지우고 새 `Window` 노드를 넣으면서 그 노드에 `DragFromPointer` 속성을 붙입니다.
- **`DragFromPointer { pointer_id, anchor_x, anchor_y }`.** "지금 눌려 있는 그 포인터 아래에, 이 창 내용의 (anchor_x, anchor_y) dp 지점이 오도록 창을 놓고, 버튼을 놓을 때까지 포인터를 따라 옮겨라"라는 뜻입니다. Host는 화면 좌표를 몰라도 됩니다(FR-46.3). 화면에서 포인터가 어디 있는지는 Renderer가 압니다. `anchor`는 보통 탭을 누른 자리(`Down`의 노드 기준 좌표)에 새 창 안에서 탭이 놓일 자리를 더한 값입니다.
- Renderer는 이 속성을 받으면 원래 창의 캡처를 끝내고(캡처한 노드에는 `Cancel`, FR-46.2), 새 창을 열어 포인터 아래에 놓고, 그 포인터가 놓일 때까지 창을 따라 옮깁니다. 따라 옮기는 방법(OS의 창 이동 루프에 넘기기, 매 포인터 이동마다 창 위치 바꾸기)은 Renderer가 플랫폼마다 고릅니다. 요구는 결과입니다. **끄는 동안 매 프레임 창의 anchor 지점이 포인터에서 1dp 안에 있습니다.**
- 이 속성은 창이 처음 열릴 때만 읽습니다. 이미 열린 창에 나중에 붙이면 무시합니다. 그 포인터가 이미 놓였으면 창은 그 자리에 열리고 끌기는 시작하지 않습니다.
- **끄는 동안과 끝.** Renderer는 끌리는 창의 `Window` 노드에 `WindowDrag` 이벤트를 보냅니다. `phase: u32`(`Move=1`, `End=2`, `Cancel=3`), 포인터의 화면 좌표 `screen_x, screen_y: f32`(dp), 그 아래에 있는 다른 창의 `Window` 노드 id `over_window: u32`(없으면 0)입니다. `Move`는 프레임당 한 번으로 합칩니다(FR-46.4와 같은 규칙). `End`는 버튼을 놓았을 때, `Cancel`은 OS가 끌기를 가져가거나 `Esc`를 눌렀을 때 한 번 옵니다.
- **합치기.** 다른 창의 노드가 `OnWindowDragOver` 핸들러를 등록하면, 끌리는 창 아래에 그 노드가 올 때 그 노드에 `WindowDragOver`가 옵니다. `kind: u32`(`Enter=1`, `Move=2`, `Leave=3`, `Drop=4`), 끌리는 창의 `Window` 노드 id `window: u32`, 노드 기준 좌표 `x, y: f32`(dp, FR-46.3과 같은 규칙)입니다. 탭 줄이 이것을 구독하면 놓일 자리를 보여 주고, `Drop`에서 앱이 탭을 그 창으로 옮긴 뒤 끌던 `Window` 노드를 지웁니다. 핸들러를 등록한 노드가 없으면 이 이벤트는 경계를 건너지 않습니다.
- 끄는 동안 포인터 아래의 판정에서 끌리는 창 자신은 빠집니다.
- 이 흐름에 새 경계 함수는 없습니다. 속성 하나, 이벤트 둘, 핸들러 속성 하나입니다.

#### 53.7.1 모바일과 시스템이 만드는 창

모바일에서 끌어 낸 탭으로 창을 만드는 주체는 앱이 아니라 시스템입니다. 탭을 화면 가장자리나 분할 자리에 놓으면 시스템이 새 장면이나 Activity를 만들고, 앱은 그 뒤에 그것이 무엇인지 듣습니다. 그래서 순서가 데스크톱과 반대이고, 그 순서를 `TearOffKey` 하나로 맞춥니다.

- **`TearOffKey`(문자열) 속성.** 떼어 낼 수 있는 노드(탭)에 붙입니다. 값은 떼어 낸 뒤 생길 창의 `RestoreKey`입니다. 이 속성이 붙은 노드를 사용자가 길게 눌러 끌면 Renderer가 플랫폼의 끌어 놓기를 시작합니다.
  - **iPadOS**: `UIDragInteraction`의 `NSItemProvider`에 `NSUserActivity`(활동 종류는 앱의 창 활동, `userInfo`에 키)를 등록합니다. Safari의 탭과 같은 방식이고, 화면 가장자리에 놓으면 시스템이 새 장면을 만듭니다.
  - **Android 15(API 35) 이상**: `View.startDragAndDrop`의 `ClipData` 항목에 창 Activity를 띄우는 `PendingIntent`(키를 실은 인텐트)의 `IntentSender`를 싣고(`ClipData.Item.Builder.setIntentSender`), `View.DRAG_FLAG_START_INTENT_SENDER_ON_UNHANDLED_DRAG`로 끌기를 시작합니다. 둘 다 API 35에서 생긴 공개 API입니다. 앱의 어느 창도 받지 않는 자리(분할 화면 자리, 자유 형태 창의 빈 자리)에 놓으면, 그 `IntentSender`로 Activity를 띄울지는 시스템이 화면 크기와 창 방식을 보고 정합니다(drag to split). 처음에 적었던 `ClipDescription.MIMETYPE_APPLICATION_ACTIVITY`와 그 `PendingIntent`를 싣는 추가 값은 숨은 API여서 API 34, 35, 36의 SDK에 없습니다. 그래서 그 길을 쓰지 않고, 공개 API가 있는 Android 15부터 끌기를 시작합니다 `[leader, 2026-11-23]`. Android에서 창 방식을 쓰는 앱은 그 Activity가 인스턴스 여럿을 지원한다고 선언합니다(매니페스트 속성 `android.window.PROPERTY_SUPPORTS_MULTI_INSTANCE_SYSTEM_UI`, crate의 `android-multi-instance` 기능이 켭니다). 이 선언이 없으면 시스템은 놓은 탭을 거절하고 창을 열지 않습니다 `[leader, 2026-11-23]`.
  - **Android 15 미만, iPhone**: 끌어서 창을 만드는 길이 시스템에 없습니다. Renderer는 끌기를 시작하지 않고, 앱은 같은 일을 메뉴 동작("새 창에서 열기")으로 내어 줍니다. 메뉴 동작은 `Window` 노드를 그냥 넣는 것이고 53.9의 플랫폼별 열기가 그대로 적용됩니다.
  - **데스크톱**: 같은 속성이 같은 일을 합니다. 그 노드를 누른 포인터가 창 밖으로 나가면 Renderer가 `WindowRequested`(키, 요청 번호)를 보내고, 앱이 그 배치에서 넣은 `Window` 노드에 Renderer가 `DragFromPointer`를 대신 붙여 53.7대로 따라 옮깁니다. anchor는 누른 자리입니다. 그래서 탭을 떼어 내는 앱의 코드는 플랫폼마다 다르지 않습니다. 53.7의 Host가 정하는 길은 그대로 남습니다.
- 시스템이 새 창을 만들면 Renderer가 루트에 `WindowRequested`(키)를 보내고, 앱은 그 키의 `Window` 노드를 넣고 원래 창의 탭을 지웁니다. 놓은 자리가 창을 만들지 않았으면(끌기 취소, 같은 창 안에 놓음) `WindowRequested`가 오지 않고 탭은 제자리에 있습니다.
- 끌어 놓기 세션 자체는 플랫폼의 것이고, 놓이는 쪽이 같은 앱의 다른 창이면 53.7의 `WindowDragOver`가 그 창의 구독 노드에 옵니다(iPadOS의 `UIDropInteraction`, Android의 `OnDragListener`). 합치기는 데스크톱과 같습니다. 끌리는 것이 창이 아니라 시스템의 끌어 놓기에 실린 탭이면(Android, iPadOS) `WindowDragOver`의 `window`는 탭이 지나는 창, 곧 받는 창의 `Window` 노드 id이고, 어느 탭인지는 끌어 놓기의 내용이 나릅니다. 탭이 나온 창 자신은 판정에서 빠집니다 `[leader, 2026-11-23]`.

#### 53.8 프로그램으로 옮기기와 크기 바꾸기

- `Position`과 `Size`를 바꾸면 창이 그 값으로 옮겨지고 바뀝니다. 결과는 `WindowMoved`로 돌아옵니다. 창 관리자가 다른 값을 고르면(화면 밖, 작업 표시줄 위) 돌아오는 값이 실제 값입니다.
- 사용자가 끌어서 옮기거나 크기를 바꾼 것도 `WindowMoved`로 옵니다. Host가 이 값을 `Position`과 `Size`에 다시 넣을 필요는 없습니다. Renderer는 속성 값이 **바뀔 때만** 창에 적용하고, 사용자가 옮긴 자리를 앱이 들고 있는 옛 값으로 되돌리지 않습니다.
- 창의 바깥 틀 좌표는 화면 dp이고, 화면이 여러 개면 주 화면 기준의 한 좌표계입니다. 화면마다 배율이 다를 때 dp는 그 창이 있는 화면의 배율로 셉니다.

#### 53.9 플랫폼 범위

같은 Rust API(`Window` 노드, 닫기 요청, 이벤트의 창 id, `TearOffKey`)가 모든 플랫폼에서 돕니다. 플랫폼이 다르게 하는 것은 "창이 무엇인가"와 아래의 한계뿐입니다.

| 플랫폼 | 창 하나 | 범위 |
|---|---|---|
| macOS | `NSWindow` | 필수. 앱과 창의 수명이 따로인 플랫폼이라 53.6의 `KeepRunning`이 기본 |
| Windows | `HWND`, 메시지 루프 하나 | 필수 |
| Linux (X11) | X 창, 연결 하나 | 필수 |
| Android | Activity 하나 | 필수 |
| iPadOS | `UIWindowScene` 하나 | 필수 |
| iOS(iPhone) | `UIWindowScene` 하나, 한 번에 하나만 보임 | 필수 |
| Linux (Wayland 직접) | 해당 없음 | 데스크톱 렌더러의 Linux 창은 X11이고 Wayland에서는 XWayland로 돕니다. Wayland 프로토콜은 앱이 창의 화면 위치를 정하거나 읽는 길을 주지 않으므로, Wayland 창을 직접 열게 되면 `Position`과 `DragFromPointer`의 따라 옮기기는 `xdg_toplevel.move`로 바꿔야 합니다. 그때 이 항목을 고칩니다 |
| Web | 해당 없음 | 브라우저 탭 하나가 문서 하나입니다. `window.open`은 다른 문서이고 같은 wasm 메모리를 나누지 않습니다(PR-6) |
| GraalVM native-image 경로 | 해당 없음 | 출시되지 않는 경로입니다(D4). JVM 개발 셸(D7)은 Compose Desktop의 `Window`를 그대로 써서 여러 창을 엽니다 |

**Android.**

- 창 하나가 Activity 하나이고, 모든 Activity가 같은 프로세스에서 Host 하나와 노드 표 하나를 나눠 씁니다. Host의 수명은 Activity가 아니라 프로세스의 것입니다. 첫 Activity가 Host를 초기화하고, 뒤의 Activity는 이미 있는 Host에 자기 `Window` 노드의 하위를 그리는 `ComposeView`를 붙입니다. PR-5의 "Activity가 프로세스와 루프를 소유한다"는 첫 Activity가 그 일을 시작한다는 뜻으로 읽고, Activity 하나가 끝나도 Host를 닫지 않습니다.
- 첫 `Window` 노드는 앱을 연 Activity가 그립니다. 그 뒤의 `Window` 노드마다 Renderer는 창 Activity를 `FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASK`로 띄우고, 분할 화면을 지원하는 기기에서는 `FLAG_ACTIVITY_LAUNCH_ADJACENT`를 더합니다. 다만 여는 창이 자유 형태 창일 때 `Position`이 있는 창은 나란히 요청하지 않습니다. 나란히 요청하면 시스템이 위치와 크기를 버리고, 여는 창이 자유 형태가 아니면 나란히 요청하지 않아도 시스템이 위치를 쓰지 않기 때문입니다([leader 승인], darkpyonix leader, 2026-12-26, #1234). 여는 창이 자유 형태인지 알려 주는 공개 API가 없어 창 크기로 판단합니다. 멀티 윈도 상태이고 가로와 세로가 모두 화면보다 작으면 자유 형태로 보므로, 화면의 가로나 세로를 꽉 채운 자유 형태 창은 알아보지 못하고 나란히 요청합니다. 그래서 창마다 최근 작업에 따로 나타나고, 분할 화면, 자유 형태 창, 큰 화면의 데스크톱 창 모드(Android 16)에서 따로 놓입니다. 인텐트는 `Window` 노드 id와 `RestoreKey`를 싣습니다.
- 창 Activity는 앱 빌드가 매니페스트에 선언합니다(PR-5.1의 생성된 `MainActivity`와 같은 경로, `documentLaunchMode`와 `resizeableActivity`). 앱 개발자가 손으로 적지 않습니다.
- **설정 변경으로 Activity가 다시 만들어져도 창은 같은 창입니다.** 노드 표와 Host가 프로세스에 남으므로(PR-5), 새 Activity는 `savedInstanceState`의 노드 id로 같은 `Window` 노드를 다시 그립니다. `WindowClosed`도 `WindowRequested`도 가지 않습니다.
- 프로세스가 죽은 뒤 시스템이 최근 작업에서 창 Activity를 되살리면, Host는 처음부터 다시 만들어지고 Renderer는 인텐트의 `RestoreKey`로 `WindowRequested`를 보냅니다. 상태를 되살리는 것은 PR-5대로 앱의 `SaveState` 몫입니다.
- 첫 창이 아닌 Activity에서 뒤로 가기는 `WindowCloseRequested`이고, 최근 작업에서 밀어 닫으면 `WindowClosed`입니다. 앱이 `Window` 노드를 지우면 Renderer가 그 Activity를 `finishAndRemoveTask`로 닫습니다.
- 런처에서 시작한 Activity가 그릴 수 있는 `Window` 노드를 찾지 못하면(사용자가 창을 모두 닫았는데 프로세스가 남은 경우) Renderer는 빈 키로 `WindowRequested`를 보냅니다. 그 Activity는 앱이 그 배치에서 넣은 `Window` 노드를 그리고, 앱이 넣지 않으면 그 Activity만 `finish`로 닫힙니다. 다른 살아 있는 Activity가 그리는 창은 그릴 수 있는 창이 아니므로, 첫 창이 닫히고 다른 창이 열려 있을 때의 런처 시작도 그 창을 가져가지 않고 같은 요청을 보내며, 앱이 답하지 않아도 열린 창과 그 작업은 그대로 남습니다(iOS와 같아서 앱은 한곳에서 정합니다) `[leader, 2026-11-23]`.

**iOS와 iPadOS.**

- 여러 창을 쓰는 앱은 `Dioxus.toml`의 `[ios.plist]`에 `UIApplicationSceneManifest`의 `UIApplicationSupportsMultipleScenes`와 `NSUserActivityTypes`의 `dev.darkpyonix.composerust.window`를 적습니다. dx는 빌드 스크립트가 끝난 뒤 `Info.plist`를 쓰므로 crate가 대신 넣을 수 없습니다. `[leader, 2026-12-23]` 창 하나가 `UIWindowScene` 하나이고, 장면마다 `ComposeUIViewController`가 그 `Window` 노드의 하위를 그립니다. 모든 장면이 Host 하나와 메인 스레드 하나를 씁니다.
- 첫 `Window` 노드는 앱을 연 장면이 그립니다. 그 뒤의 `Window` 노드마다 Renderer는 `requestSceneSessionActivation`으로 새 장면을 요청하고, 요청에 노드 id와 `RestoreKey`를 실은 `NSUserActivity`를 붙입니다.
- **iPadOS**는 Split View, Slide Over, Stage Manager에서 장면들을 나란히 보여 줍니다.
- **iPhone**도 장면 여럿을 가질 수 있지만 한 번에 하나만 보입니다. 거기서 "새 창 열기"는 **새 장면으로 넘어가는 것**입니다. 새 장면이 앞에 오고 전에 보이던 장면은 배경으로 갑니다. 그 창은 `WindowFocusChanged(0)`을 받고 닫히지 않으며, 앱 전환기에서 다시 고를 수 있습니다. 끌어서 떼어 내기는 없습니다(53.7.1).
- **장면의 연결이 끊겨도 창은 남습니다.** 시스템은 배경의 장면을 메모리 때문에 끊었다가(`sceneDidDisconnect`) 나중에 다시 잇습니다. 끊길 때 Renderer는 그 장면의 Compose 화면만 버리고 `Window` 노드와 그 하위의 상태는 그대로 둡니다. 같은 장면 세션이 다시 이어지면(`scene(_:willConnectTo:)`의 세션 `userInfo`에 노드 id) 같은 노드를 다시 그립니다. 프로세스가 죽은 뒤에 이어지면 `RestoreKey`로 `WindowRequested`가 옵니다. 사용자가 앱 전환기에서 장면을 닫으면(`didDiscardSceneSessions`) `WindowClosed`입니다. 앱이 `Window` 노드를 지우면 Renderer가 `requestSceneSessionDestruction`으로 장면을 닫습니다.

- **해당 없는 곳에서도 여러 창 방식의 앱이 돕니다.** Web과 GraalVM 경로에서는 첫 `Window` 노드가 그 화면 하나에 그려지고, 그 뒤의 `Window` 노드는 열리지 않으며 그 노드에 `WindowUnavailable` 이벤트가 한 번 옵니다. 앱은 이것을 보고 탭을 원래 자리에 둡니다. 크래시도 `ProtocolError`도 아닙니다. 필수 플랫폼에서도 시스템이 창을 거절하면(Android의 다중 창을 끈 기기, 장면 요청의 실패) 같은 이벤트가 옵니다.

#### 53.10 와이어

- 새 위젯 `Window`. 속성은 53.3의 것(`RestoreKey` 포함)과 `DragFromPointer`, 핸들러 속성은 53.4의 이벤트마다 하나입니다. 창이 아닌 노드에 붙는 속성은 `OnWindowDragOver`와 `TearOffKey`입니다.
- 새 이벤트 `WindowCloseRequested`, `WindowFocusChanged`, `WindowMoved`, `WindowDrag`, `WindowDragOver`, `WindowUnavailable`, `WindowClosed`, `WindowRequested`, `ApplicationReopen`. `WindowRequested`만 문자열(`RestoreKey`)을 싣고, 나머지는 고정 길이이며 문자열이 없습니다(PR-4).
- 새 명령 레코드 `SetWindowTheme(node_id, theme)`(`SetTheme`의 페이로드 앞에 `node_id`), `FocusWindow(node_id)`.
- `SetWindow`의 남는 칸에 방식(`Single=0`, `Windows=1`)과 53.6의 `LastWindowClosed`를 싣습니다. 둘 다 0이면 지금의 레코드와 같은 바이트입니다.
- **경계 함수는 바뀌지 않습니다.** 진입점도 시그니처도 그대로라 PR-2의 변경이 아니라 FR-7의 스키마 변경이고, 스키마 해시가 바뀝니다.
- 번호는 구현 PR이 병합 시점의 develop(e6d4e08f)에서 쓰이지 않은 다음 자리로 정했고 아래 표에 적습니다. 값은 이 표가 정본이고, 필드 배치는 `compose-rust/src/schema.rs`와 `protocol.rs`가 정본입니다.

| 종류 | 이름 | 번호 | 값 |
|---|---|---|---|
| 위젯 | `Window` | 45 | 코어 위젯의 다음 번호 |
| 명령 | `SetWindowTheme` | 23 | `node_id`, 그 뒤에 `SetTheme`의 페이로드(레코드 길이 60) |
| 명령 | `FocusWindow` | 24 | `node_id`(레코드 길이 8) |
| 이벤트 | `WindowCloseRequested` | 39 | 없음 |
| 이벤트 | `WindowFocusChanged` | 40 | `focused: u32`(0, 1) |
| 이벤트 | `WindowMoved` | 41 | `x, y, width, height: f32` |
| 이벤트 | `WindowDrag` | 42 | `phase: u32`(`Move=1`, `End=2`, `Cancel=3`), `screen_x, screen_y: f32`, `over_window: u32` |
| 이벤트 | `WindowDragOver` | 43 | `kind: u32`(`Enter=1`, `Move=2`, `Leave=3`, `Drop=4`), `window: u32`, `x, y: f32` |
| 이벤트 | `WindowUnavailable` | 44 | 없음 |
| 이벤트 | `WindowClosed` | 45 | 없음 |
| 이벤트 | `WindowRequested` | 46 | `request: u32`, `RestoreKey` 문자열(레코드 길이 28과 문자열) |
| 이벤트 | `ApplicationReopen` | 47 | 없음 |
| 속성 | `WindowTitle` | 150 | 문자열 |
| 속성 | `WindowSize` | 151 | 바이트 8: `width, height: f32`(dp) |
| 속성 | `WindowMinSize` | 152 | 바이트 8: `width, height: f32`(dp) |
| 속성 | `WindowResizable` | 153 | 불리언 |
| 속성 | `WindowChrome` | 154 | 정수(`Chrome` 번호) |
| 속성 | `WindowTitleBar` | 155 | 정수(`TitleBar` 번호) |
| 속성 | `WindowIcon` | 156 | 정수(에셋 id) |
| 속성 | `WindowPosition` | 157 | 바이트 8: `x, y: f32`(화면 dp). 값을 지우면 플랫폼이 놓음 |
| 속성 | `WindowRestoreKey` | 158 | 문자열 |
| 속성 | `WindowZoomLevel` | 159 | 정수(-8에서 8) |
| 속성 | `DragFromPointer` | 160 | 바이트 12: `pointer_id: u32`, `anchor_x, anchor_y: f32` |
| 속성 | `OnWindowCloseRequested` | 161 | 정수(핸들러 id) |
| 속성 | `OnWindowFocusChanged` | 162 | 정수(핸들러 id) |
| 속성 | `OnWindowMoved` | 163 | 정수(핸들러 id) |
| 속성 | `OnWindowDrag` | 164 | 정수(핸들러 id) |
| 속성 | `OnWindowUnavailable` | 165 | 정수(핸들러 id) |
| 속성 | `OnWindowClosed` | 166 | 정수(핸들러 id) |
| 속성 | `OnWindowDragOver` | 167 | 정수(핸들러 id). 창이 아닌 노드에 붙음 |
| 속성 | `TearOffKey` | 168 | 문자열. 창이 아닌 노드에 붙음 |

- `SetWindow`의 방식과 마지막 창 정책은 기존 레코드의 `resizable` 낱말(`u16`)의 남는 비트에 싣습니다. 0비트가 `resizable`, 8에서 11비트가 방식(`Single=0`, `Windows=1`), 12에서 15비트가 `LastWindowClosed`(`Exit=0`, `KeepRunning=1`)입니다. 그 밖의 비트가 서 있으면 `ProtocolError`입니다.
- `WindowRequested`와 `ApplicationReopen`은 루트의 이벤트라 `node_id`와 `handler_id`가 모두 0입니다. 나머지 창 이벤트는 `Window` 노드의 id를 `node_id`로, 그 노드에 등록된 핸들러 id를 `handler_id`로 싣습니다. `WindowDragOver`는 구독한 노드의 id를 `node_id`로 싣습니다. 페이로드의 `window`는 창이 끌릴 때는 끌리는 창의 id이고, 시스템의 끌어 놓기에 실린 탭이 지날 때(Android, iPadOS)는 그 탭을 받는 창의 id입니다(53.7.1). `[leader, 2026-12-23]`
- 속성 번호는 150에서 시작하는 새 블록입니다. 140에서 142가 마지막 블록의 끝이고, 143에서 149는 그 블록의 몫으로 남깁니다.

#### 53.11 수용 기준

Rust 테스트와 Kotlin 인터프리터 테스트는 CI의 "Test"에서, 창을 실제로 여는 검사는 포크의 창 모듈 검사와 compose-rust의 데스크톱 렌더러 검사(macOS, Windows, Linux Xvfb)에서 가상 입력으로 돕니다. 모바일은 Android 에뮬레이터의 계측 테스트와 iOS 시뮬레이터(iPhone, iPad)의 XCUITest에서 돕니다. 플랫폼마다의 한계(53.3의 무시되는 속성, 53.7.1의 끌기가 없는 곳, 53.9의 iPhone)는 기준 안에 적힌 대로이고, 그 밖의 기준은 모든 필수 플랫폼에 같게 적용됩니다.

1. `launch(app)`으로 띄운 한 창짜리 앱의 초기 배치가 이 변경 전과 바이트 단위로 같습니다(fr53_single_window_app_batches_are_unchanged).
2. 여러 창 방식에서 루트에 `Window` 노드 둘을 넣으면 플랫폼 창이 둘 열리고, 하나를 지우면 그 창만 닫힙니다(fr53_window_nodes_open_and_close_platform_windows). 인터프리터는 가짜 창 백엔드로, 데스크톱 세 플랫폼은 실제 창으로 확인합니다.
3. 두 창이 같은 상태를 읽을 때, 한 창의 핸들러가 그 상태를 바꾸면 돌아온 배치 하나에 두 창의 변경이 함께 들어 있고, 한 스냅샷으로 적용됩니다(fr53_windows_share_state_in_one_batch).
4. 창 셋이 열린 채 워커가 `request_frame`을 여러 번 불러도 프레임당 `render_frame`은 한 번입니다(fr53_one_render_frame_serves_every_window).
5. 둘째 창의 크기 클래스 전환, 확대, 밀도 변화가 그 창의 `Window` 노드 id로 오고, 그 창 안의 `use_window_size()`만 깨어납니다. 첫째 창의 composable은 다시 실행되지 않습니다(fr53_window_events_name_their_window).
6. 닫기 버튼은 `WindowCloseRequested`만 보내고, 앱이 노드를 지울 때까지 창은 열려 있습니다(fr53_close_request_leaves_the_window_to_the_app).
7. `Exit`에서 마지막 창을 지우면 `compose_rust_renderer_run`이 0을 돌려주고, `KeepRunning`에서는 루프가 계속 돌며 새 `Window`를 넣으면 창이 다시 열립니다(fr53_last_window_closed_policy). macOS의 `ApplicationReopen`은 손으로 확인합니다.
8. 창 사이로 포커스를 옮기면 잃는 창과 얻는 창에 `WindowFocusChanged`가 한 번씩 옵니다. `FocusWindow`로 앞에 가져온 창이 키 창이 됩니다(fr53_focus_moves_between_windows).
9. `Position`을 바꾸면 창이 옮겨지고 `WindowMoved`가 1dp 안의 값을 돌려줍니다. 사용자가 옮긴 창은 앱이 같은 속성 값을 다시 보내도 되돌아가지 않습니다(fr53_programmatic_move_and_user_move).
10. 가상 입력으로 탭 노드를 눌러 창 밖으로 200dp 끌면, Host가 넣은 `DragFromPointer` 창이 열리고 놓을 때까지 매 프레임 anchor가 포인터에서 1dp 안에 있으며, 놓으면 `WindowDrag(End)`가 포인터의 화면 좌표와 함께 한 번 옵니다(fr53_torn_off_window_follows_the_pointer). macOS, Windows, Linux에서 돕니다.
11. 끌리는 창을 다른 창의 구독 노드 위로 옮겨 놓으면 그 노드가 `Enter`, `Move`, `Drop`을 노드 기준 좌표로 받고, 끌리는 창 자신은 판정에서 빠집니다(fr53_drag_over_reaches_the_drop_target).
12. 새 레코드와 이벤트가 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩됩니다(프로토콜 벡터, fr53_window_records_round_trip). 루트가 아닌 자리의 `Window`와 창 사이의 `Move`는 `ProtocolError`이고 프로세스는 계속 돕니다(nfr7_misplaced_window_is_a_protocol_error).
13. Web 렌더러에서 둘째 `Window` 노드는 `WindowUnavailable` 한 건을 받고, 첫째 창은 그대로 그려집니다(fr53_unsupported_platform_reports_unavailable).
14. 창 셋이 열린 장면에서 정상 상태 프레임의 Host 할당이 0이고 프레임 시간이 NFR-9 예산 안입니다. 둘째 창을 여는 데 드는 메모리를 플랫폼마다 재어 이 항목에 기록합니다.
    - **macOS(Kotlin/Native, Apple Silicon, 2026-11-13, #405).** `scripts/parity/macos-windows.sh`로 다중 창 픽스처를 창 1, 2, 3개로 띄우고 30초 쉬게 해 잰 값입니다. 유휴 CPU는 1.03%, 1.07%, 1.16%(다시 잰 값 0.70%, 0.94%, 1.03%), 쉬는 동안의 초당 프레임은 0.63, 0, 0(다시 잰 값 0.07, 0, 0), 메모리 풋프린트는 44, 51, 71MB(다시 잰 값 43, 57, 71MB)입니다. 둘째 창은 7MB와 14MB로 재졌습니다. 메인 런 루프의 60Hz 타이머가 장면들을 돌리므로(포크가 `NSApplication.run()` 아래에서 창 이벤트를 비우지 않음) 이 값에는 그 타이머가 들어 있습니다. Host 할당과 프레임 시간은 이 측정에 들어 있지 않습니다.
15. **Android(에뮬레이터, 계측 테스트).** 둘째 `Window` 노드를 넣으면 같은 프로세스에 둘째 Activity가 따로의 작업(`ActivityManager.appTasks`가 둘)으로 뜨고, 한 Activity의 핸들러가 쓴 상태가 다른 Activity의 화면에 같은 배치로 반영됩니다(fr53_android_second_window_is_a_second_activity). 둘째 Activity를 회전시켜도 같은 노드 id를 그리고 상태가 남으며 `WindowClosed`, `WindowRequested`가 가지 않습니다(fr53_android_recreation_keeps_the_window). 뒤로 가기는 `WindowCloseRequested`, 노드를 지우면 Activity가 끝나고 작업이 사라집니다(fr53_android_back_and_remove_close_the_activity). 태블릿 에뮬레이터(API 35 이상)에서 `TearOffKey` 노드를 UiAutomator로 끌어 분할 자리에 놓으면 `WindowRequested`가 그 키로 오고, 자유 형태 창을 켠 에뮬레이터에서 `Position`과 `Size`가 처음 크기로 쓰입니다(fr53_android_drag_to_split_requests_a_window, fr53_android_launch_bounds_follow_position_and_size).
16. **iPadOS(iPad 시뮬레이터, XCUITest).** 둘째 `Window` 노드를 넣으면 `connectedScenes`가 둘이 되고 두 장면이 같은 상태를 그립니다(fr53_ipados_second_window_is_a_second_scene). 장면의 연결 끊김과 다시 이음을 장면 대리자 호출로 재현했을 때 같은 노드 id와 상태를 그립니다(fr53_ios_scene_reconnect_keeps_the_window). `TearOffKey` 노드의 끌기가 키를 실은 `NSUserActivity`를 등록하고(fr53_ipados_tear_off_registers_a_user_activity), 화면 가장자리로 끌어 놓으면 `WindowRequested`가 그 키로 옵니다(fr53_ipados_drop_at_edge_requests_a_window).
17. **iOS(iPhone 시뮬레이터).** 둘째 `Window` 노드를 넣으면 새 장면이 앞에 오고, 전 장면은 `WindowFocusChanged(0)`을 받고 닫히지 않습니다. `TearOffKey` 노드는 끌기를 시작하지 않습니다(fr53_iphone_new_window_switches_scene).
18. 프로세스를 죽인 뒤 Android의 최근 작업과 iOS의 장면 세션에서 창을 되살리면 `RestoreKey`로 `WindowRequested`가 오고, 앱이 그 배치에서 넣은 노드가 그 창에 그려집니다. 넣지 않으면 그 창은 닫힙니다(fr53_restored_window_is_matched_by_restore_key).
19. **사람이 확인합니다.** 둘째 창에서 IME 조합(§6)과 스크린 리더(§7, VoiceOver, 내레이터, Orca, TalkBack)가 첫째 창과 같게 동작합니다. Android의 데스크톱 창 모드와 iPadOS의 Stage Manager에서 창 넷을 나란히 놓고 탭을 떼어 내고 합쳐 봅니다. 확인한 날짜와 운영체제를 이 항목에 적습니다.
20. 종료 Apple 이벤트를 받으면 `NSApplication.run()`이 돌아오고, 그 뒤의 코드가 한 번 돕니다(fr53_a_quit_from_the_system_lets_the_loop_return).
21. 앱 메뉴에 종료 항목이 ⌘Q로 있고, 같은 길로 끝납니다(fr53_the_application_menu_quits_the_same_way).
22. 종료로 끝난 실행은 열려 있던 창의 키를 남기고, 마지막 창이 닫혀 끝난 실행은 남기지 않습니다(fr53_a_quit_remembers_the_open_windows).
23. 손 확인(macOS): Dock의 종료, ⌘Q, 로그아웃, 빨간 단추.

#### 53.12 열린 질문

- Chrome처럼 끄는 도중에 다른 창의 탭 줄에 닿으면 바로 그 창에 붙고 끌기가 탭 끌기로 이어지는 것. 53.7은 놓을 때 합칩니다(VS Code의 방식). 이어 붙이려면 창 이동이 다른 창의 포인터 캡처로 넘어가야 하고, 그 방법이 플랫폼마다 다릅니다.
- 소유된 창(부모 창 위에 늘 떠 있는 도구 창, 모달 창)을 `Window`의 자식 `Window`로 둘지.
- 메뉴(FR-30)의 자리. macOS의 메뉴 막대는 앱에 하나이고 Windows와 Linux의 메뉴는 창마다입니다. 키 창이 바뀔 때 메뉴를 바꾸는 규칙이 필요합니다.
- 창의 위치와 크기를 다음 실행에 되살리는 일을 Renderer가 할지(FR-43의 확대 수준처럼), 앱이 `WindowMoved`로 들고 있다가 `Position`으로 돌려줄지.

### FR-62 `ScrollColumn`과 `ScrollRow`의 프로그래밍 방식 스크롤 (`Agreed`, 이슈 #385)

요청한 쪽: Ember(대화 로그, 터미널 출력, 탭 스트립에서 새 항목이나 끝으로 스크롤하고 현재 스크롤 위치에 따라 "아래로 이동" 버튼을 보이기). `ScrollColumn`과 `ScrollRow`의 스크롤 상태는 Renderer에 있으나(INTENT D5), 앱이 스크롤 위치를 읽거나 목표 위치로 이동을 요청할 손잡이가 없었습니다.

- `ScrollState`와 `remember_scroll_state() -> ScrollState`를 둡니다.
  - `state.offset() -> f32`: 현재 스크롤 위치(dp). 읽은 스코프는 위치가 바뀔 때 다시 실행됩니다.
  - `state.max_offset() -> f32`: 스크롤할 수 있는 최대 거리(dp). 읽은 스코프는 최대 거리가 바뀔 때 다시 실행됩니다.
  - `state.viewport_size() -> f32`: 주축의 뷰포트 크기(dp). `ScrollColumn`은 높이, `ScrollRow`는 폭입니다. 읽은 스코프는 크기가 바뀔 때 다시 실행됩니다. 한 쪽씩 넘기는 화살표가 창 폭으로 짐작하지 않고 이 값만큼 옮길 수 있게 합니다([leader, 2026-11-21], 이슈 #818).
  - `state.scroll_to(dp: f32)`: 주어진 위치(dp)로 즉시 이동을 요청합니다.
  - `state.animate_scroll_to(dp: f32)`: 주어진 위치(dp)로 부드러운 이동을 요청합니다.
- `ScrollColumnScope`와 `ScrollRowScope`에 `.scroll_state(&ScrollState)`를 둡니다. 붙이지 않은 `ScrollColumn`과 `ScrollRow`는 어떤 속성도 핸들러도 더 내보내지 않습니다.
- 와이어 표현은 새 태그를 만들지 않고 기존 속성과 이벤트를 재사용합니다:
  - 이동 요청이 있을 때 `Value(target_dp)`, `Determinate(animate)`, `Count(revision)`를 `ScrollColumn`/`ScrollRow` 노드에 보냅니다(`revision`이 증가하므로 같은 `0.0` 위치로 거듭 `scroll_to(0.0)`을 불러도 매번 실행됩니다).
  - `OnRangeRequested` 핸들러가 붙은 `ScrollColumn`/`ScrollRow`는 스크롤 위치나 최대 스크롤 거리가 바뀔 때 `RangeRequested(node_id, handler_id, offset_dp.to_bits() as i32, max_offset_dp.to_bits() as i32)`로 두 `f32`(dp)를 정확히 보고합니다. 이 와이어 보고는 그대로 남습니다. 다만 `ScrollState`는 아래와 같이 이 보고를 읽지 않으므로, `ScrollState`를 붙인 컨테이너에는 이 핸들러가 없고 Renderer도 그 컨테이너에는 `RangeRequested`를 보내지 않습니다. 이 핸들러를 직접 붙이는 Host만 이 보고를 받습니다.
- **`ScrollState`는 `ScrollChanged` 보고를 읽습니다**([leader, 2026-11-21], 이슈 #818). `scroll_state`를 붙인 `ScrollColumn`/`ScrollRow`는 `OnRangeRequested` 대신 FR-80의 `OnScrollChanged` 핸들러(속성 태그 186)를 답니다. `ScrollState`는 Renderer의 `ScrollChanged` 보고에서 주축의 세 값을 읽습니다. `ScrollColumn`은 `y_px`, `max_y_px`, `viewport_height_px`이고, `ScrollRow`는 `x_px`, `max_x_px`, `viewport_width_px`입니다. 보고가 최대 거리를 직접 실으므로 내용 크기에서 빼서 구하지 않습니다.
  - 단위([leader, 2026-11-21], 리더가 이 식을 확인함). 보고는 물리 픽셀이고 세 값은 레이아웃 dp입니다. `dp = px ÷ (scale × 1.2^level)`입니다. `scale`은 `DensityChanged`(FR-43.1)의 값이고, `1.2^level`은 `ZoomChanged`(FR-43)의 `level`에서 나오는 앱의 확대 몫(`Zoom::app()`)입니다. 둘 다 그 컨테이너가 있는 창의 것입니다. FR-80이 CSS px에 쓰는 `k`(운영체제 글자 크기까지 곱한 배율)를 쓰지 않는 이유가 있습니다. Renderer는 네이티브 위젯을 `Density(scale × 1.2^level, fontScale = 운영체제 글자 크기)`로 그리므로, 운영체제 글자 크기는 dp 길이에 들어가지 않습니다. 이 식이어야 `offset()`이 `scroll_to`가 받는 dp와 같고, 지금까지 `RangeRequested`가 보고하던 dp와도 같습니다. 값은 보고가 올 때 바꿉니다. 밀도나 배율이 바뀌면 Renderer가 새 픽셀 값으로 보고를 다시 보내므로(FR-80), 그때 다시 바뀝니다.
  - 첫 보고 전에는 세 값이 모두 `0.0`입니다. `offset()`과 `max_offset()`이 지금 첫 보고 전에 돌려주는 값과 같습니다. 음수는 `0.0`으로 읽고, 유한하지 않은 값은 그 칸을 바꾸지 않습니다. 뷰포트가 0인 보고를 받으면 `viewport_size()`는 `0.0`입니다.

수용 기준.
1. `ScrollColumn().scroll_state(&s)`에서 `s.scroll_to(120.0)`을 부르면 렌더러의 스크롤 위치가 120dp로 이동하고, 사용자나 코드가 스크롤한 뒤 `s.offset()`과 `s.max_offset()`이 갱신됩니다(`fr_62_scroll_state_moves_and_reports_offset_and_max`, 그리고 `ScrollChanged`로는 `fr62_scroll_state_container_reports_offset_max_and_viewport_through_scroll_changed`).
2. `scroll_to(0.0)`을 두 번 연속 불러도 `Count(revision)`가 증가하여 매번 와이어 레코드가 나갑니다(`fr62_scroll_state_sends_target_and_reads_offset_from_scroll_changed`).
3. `scroll_state`를 붙인 컨테이너는 `OnScrollChanged`를 보내고 `OnRangeRequested`는 보내지 않습니다(`fr62_scroll_state_subscribes_scroll_changed_and_not_range_requested`). `viewport_size()`는 첫 보고 전에 `0.0`이고(`fr62_viewport_size_is_zero_before_the_first_report`), 보고 뒤에는 `ScrollColumn`의 높이(`fr62_viewport_size_reads_the_height_of_a_scroll_column`)와 `ScrollRow`의 폭(`fr62_viewport_size_reads_the_width_of_a_scroll_row`)입니다. 밀도 2와 확대 수준 1에서 720px는 300dp입니다(`fr62_scroll_state_converts_pixels_with_the_density_and_the_app_zoom`). 뷰포트가 0인 보고 뒤에는 `0.0`입니다(`fr62_a_report_with_no_viewport_reads_as_zero`). 운영체제 글자 크기가 1이 아니어도 세 값은 레이아웃 dp 그대로입니다. 표시 배율 1.5, 확대 수준 2에서 글자 크기가 1.0에서 1.3으로 바뀌어 `k`가 움직여도, 같은 보고는 같은 `offset()`, `max_offset()`, `viewport_size()`가 됩니다(`fr62_scroll_state_values_do_not_move_with_the_system_text_size`).

**스크롤 맞춤**(이슈 #547). `ScrollRow`과 `ScrollColumn`에 `snap(Snap)`이 있습니다. `Snap::None`(기본)과 `Snap::ItemStart`입니다. `ItemStart`이면 끌기나 튕기기가 끝난 뒤 가장 가까운 직접 자식의 시작 가장자리가 보이는 영역의 시작에 맞춰 멈춥니다(CSS `scroll-snap-type: x mandatory`와 `scroll-snap-align: start`). Compose의 snap fling 동작으로 그립니다. 속성 `Snap` 하나를 보내고, 부르지 않으면 보내지 않습니다. 수용 기준: 폭 390dp인 `ScrollRow` 안의 390dp 자식 셋에서 첫 자식의 절반을 넘게 끌고 놓으면 둘째 자식의 시작에 멈추고, 절반이 안 되게 끌면 첫 자식으로 돌아옵니다(fr62_scroll_row_snaps_to_item_start). `Snap::None`은 지금과 같습니다.

**스크롤바 모양**(이슈 #1059, [leader] (darkpyonix leader, 2026-12-11; 목업 토큰을 따르기로 결정)). `ScrollRow`과 `ScrollColumn`에 `scrollbar(ScrollbarWidth)`가 있습니다. `ScrollbarWidth::Auto`(기본), `ScrollbarWidth::Thin`, `ScrollbarWidth::None`이고, CSS `scrollbar-width`의 `auto`, `thin`, `none`에 대응합니다(`::-webkit-scrollbar { display: none }`과 폭 0도 `None`입니다). 모양은 디자인 시스템의 스크롤 토큰(`ScrollStyle`)을 따릅니다. 막대는 스크롤 축 끝 가장자리에 내용 위로 겹쳐 그리고, 굵기는 `Auto`에서 `scrollbarThickness`(기본 4dp), `Thin`에서 그 절반, 색은 `scrollbarColor`(기본 `OutlineVariant` 역할)입니다. `persistentScrollbar`가 false인 시스템에서는 스크롤하는 동안 나타나고 멈추면 사라지며, true이면 늘 보입니다. 내용이 영역보다 짧으면 어느 값에서도 막대를 그리지 않습니다. `None`이면 막대를 그리지 않고 스크롤은 그대로 됩니다. 막대 색을 앱이 정하는 길은 두지 않습니다. 목업이 쓰는 것은 `none`과 `thin`뿐이고, 색은 디자인 시스템이 정합니다. 속성 `ScrollbarWidth` 273 하나를 보내고(`Thin`은 1, `None`은 2), `Auto`이면 보내지 않습니다. 다른 위젯에 오면 `ProtocolError`를 보내고 무시합니다.

수용 기준.
1. `scrollbar`를 부르지 않은 컨테이너와 `ScrollbarWidth::Auto`는 속성을 보내지 않고, `Thin`은 1, `None`은 2를 보냅니다(fr62_scrollbar_width_round_trips).
2. 내용이 넘치는 `ScrollColumn`을 스크롤하는 동안 끝 가장자리에 굵기 4dp, `OutlineVariant` 색의 막대가 보이고, 스크롤이 멈추면 사라집니다(fr62_scrollbar_auto_follows_design_system_tokens). `Thin`이면 굵기가 2dp입니다(fr62_scrollbar_thin_is_half_the_token_thickness).
3. `None`인 `ScrollRow`는 스크롤하는 동안에도 막대를 그리지 않고, 끌면 스크롤됩니다(fr62_scrollbar_none_hides_the_bar_and_keeps_scrolling).
4. 내용이 영역에 다 들어가면 막대를 그리지 않습니다(fr62_scrollbar_not_drawn_without_overflow).

### FR-54 화면 미리보기와 PNG 내보내기 (`Draft`, 이슈 #357)

요청한 쪽: 소유자(2026-10-26, "미리보기 도구는 필요할거 같아. 구현할 방향 찾아서 스펙에 추가하도록 해."). 결정과 폐기한 대안은 INTENT D24입니다. 화면 하나, 또는 상태를 정한 컴포넌트 하나를 1440, 1024, 768, 390 폭과 라이트, 다크에서 저장 후 몇 초 안에 보고, 같은 그림을 창 없이 PNG로 뽑아 목업과 나란히 놓거나 CI 이미지 시험에 씁니다. dioxus-compose의 rsx 화면에 대한 빠른 길(컴파일 없는 템플릿 반영)은 dioxus-compose SPEC FR-54입니다.

#### 54.1 미리보기 선언

- `#[Preview]`를 붙인 함수 하나가 미리보기 하나입니다. 속성 이름은 `#[Composable]`처럼 대문자로 시작합니다(INTENT D24, 소유자 2026-10-26). 함수는 `&PreviewContext`를 받아 화면을 돌려줍니다. 함수는 그 화면의 소스 옆에 둡니다.
- 속성 인자로 이름과 구성 행렬을 줍니다: `#[Preview(name = "...", sizes = [Desktop, Phone], schemes = [Light, Dark], systems = [...], scales = [1.0, 2.0], fixture = "...")]`. 비우면 `Desktop`, `Light`, 플랫폼 기본 디자인 시스템, 배율 1, 고정 데이터 없음입니다.
- 크기 이름과 논리 크기(dp)입니다. `Desktop` 1440x900, `Laptop` 1024x768, `Tablet` 768x1024, `Phone` 390x844. `WxH`로 임의 크기도 줄 수 있습니다. 창 크기 등급(FR-20)은 이 크기에서 계산됩니다.
- `PreviewContext`가 주는 것: 논리 크기, 명암(FR-14), 디자인 시스템(FR-14), 배율(FR-43), 고정 데이터 이름, **고정된 현재 시각**, 고정된 난수 씨앗. 화면이 시계나 난수를 직접 읽으면 그림이 실행마다 달라지므로, 미리보기는 이 문맥에서 받아 씁니다. 기본 현재 시각은 `2026-01-01T00:00:00Z`이고 `--now`로 바꿉니다.
- 식별자는 `<크레이트>::<모듈 경로>::<함수 이름>`이고, 파일 이름은 `<식별자>@<W>x<H>@<배율>x-<명암>-<디자인 시스템>.png`입니다(`::`는 `.`로).
- **배포 빌드에는 미리보기 등록이 남지 않습니다.** 등록은 미리보기 도구가 빌드할 때만 켜집니다.
- 모으는 방법(소스 훑기, 링커 구역, 등록 매크로)은 구현이 정하되, 조건은 셋입니다. 사용자에게 `build.rs`를 요구하지 않습니다. `main` 이전에 도는 코드에 기대지 않습니다. 데스크톱 세 플랫폼에서 같은 목록이 나옵니다.

#### 54.2 도구

이름은 `compose-rust-preview`이고, 개발 머신에 `cargo install compose-rust-preview`로 한 번 설치하는 실행 파일입니다(리더 결정, 2026-10-26). 앱의 `Cargo.toml`에 줄을 더하지 않습니다.

- `compose-rust-preview list [-p <크레이트>]`: 미리보기 식별자와 구성 행렬을 출력합니다.
- `compose-rust-preview watch [-p <크레이트>] [--preview <식별자>] [--size <이름|WxH>] [--scheme light|dark] [--system <이름>] [--scale <n>]`: 대화형 미리보기 창을 엽니다(54.3).
- `compose-rust-preview export [-p <크레이트>] --preview <식별자|glob> [--size ...] [--scheme light|dark|both] [--system ...] [--scale ...] [--at-ms <n>] --out <디렉터리> [--compare <png>] [--check <기준 디렉터리>] [--max-diff <비율>] [--update]`: 창 없이 PNG를 씁니다(54.4, 54.5). 인자를 생략한 축은 미리보기의 구성 행렬 전체를 씁니다.
- 미리보기 빌드는 자기 빌드 디렉터리(`target/compose-rust-preview/`)를 씁니다. 앱의 평소 빌드 캐시를 무효로 만들지 않기 위해서입니다(NFR-12의 워크트리 격리는 그대로입니다).

#### 54.3 대화형 미리보기 (`watch`)

- 도구가 크레이트와 그 경로 의존성의 소스를 지켜봅니다. 저장되면 미리보기 실행 파일을 증분 빌드하고, 빌드가 성공하면 프로세스를 다시 띄웁니다(INTENT D24).
- **다시 띄운 창은 전과 같은 자리에 같은 크기로 같은 것을 보입니다.** 창의 위치와 크기, 고른 미리보기, 크기, 명암, 디자인 시스템, 배율을 되살립니다.
- **빌드가 실패하면 다시 띄우지 않습니다.** 마지막으로 성공한 그림이 창에 남고, 컴파일러 오류는 터미널에 나옵니다.
- 미리보기, 크기, 명암, 디자인 시스템, 배율을 바꾸는 것은 실행 중의 값이므로 빌드하지 않습니다. 단축키와 터미널 명령 두 가지로 바꿉니다.
- 저장할 때마다 도구가 시간을 단계별로 출력합니다: 저장 감지, 컴파일, 링크, 실행, 첫 프레임. 수용 기준 9와 되돌리는 조건(D24)이 이 숫자를 씁니다.
- **실행 플랫폼**: 렌더러가 데스크톱 창을 가진 곳, 곧 macOS, Linux(X11), Windows입니다. 수용의 기준 기계는 소유자의 Mac입니다. iOS, Android, 웹에서는 대화형 미리보기를 하지 않습니다. 휴대폰 폭은 데스크톱에서 그 디자인 시스템으로 그린 근사이고, iOS의 네이티브 유리 셸(14.9)과 Android 시스템 UI는 그림에 없습니다.

#### 54.4 화면 밖 그리기와 PNG (`export`)

- 렌더러에 **화면 밖 그리기 진입점 하나**(`compose_rust_renderer_draw_offscreen`, PR-2)를 더합니다. 창을 그리는 것과 같은 Compose 장면을 창 없이 만들고, Skia의 CPU 래스터 표면(RGBA 8888, premul, sRGB)에 가상 시각으로 그려 픽셀을 호출한 쪽의 버퍼에 씁니다. 창, GPU, 디스플레이 연결을 쓰지 않습니다. 데스크톱 렌더러 모두(Kotlin/Native macOS, Linux, Windows와 GraalVM)가 내보냅니다.
- PNG는 도구가 씁니다. 렌더러는 픽셀만 돌려주고, 인코딩과 텍스트 덩어리는 `compose-rust-preview`가 맡습니다. 그리는 길은 이 진입점 하나이고, JVM으로 그리는 길은 두지 않습니다.
- 그림의 픽셀 크기는 논리 크기 곱하기 배율입니다(1440x900, 배율 2면 2880x1800).
- **시계는 가상입니다.** 기본은 프레임 시각을 16ms씩 진행해 실행 중인 애니메이션(FR-41.2)이 없어질 때까지 간 뒤 그립니다. 10초를 넘으면 10초 시점을 그리고 경고합니다. `--at-ms <n>`이면 그 시각을 그립니다. 커서 깜빡임은 그리지 않습니다.
- **결정적입니다.** 같은 플랫폼과 아키텍처, 같은 렌더러 버전, 같은 미리보기와 인자에서 바이트 단위로 같은 PNG가 나옵니다. PNG의 텍스트 덩어리에 식별자, 크기, 명암, 디자인 시스템, 배율, 렌더러 버전, 플랫폼을 적고 시각은 적지 않습니다.
- 글꼴은 그 플랫폼에서 앱이 쓸 글꼴과 같습니다. 그래서 OS가 다르면 그림이 다르고, 기준 그림은 플랫폼마다 둡니다.

#### 54.5 목업 비교와 이미지 시험

- `--compare <png>`: 같은 픽셀 크기의 목업 그림을 주면 `<파일>.side.png`(왼쪽 앱, 오른쪽 목업)와 `<파일>.diff.png`(다른 픽셀을 표시)를 쓰고 다른 픽셀의 비율을 출력합니다. 크기가 다르면 늘리거나 줄이지 않고 두 크기를 말하며 0이 아닌 상태로 끝납니다.
- `--check <기준 디렉터리>`: 같은 이름의 기준 그림과 비교합니다. 기본 허용치는 0이고 `--max-diff`로 비율을 줍니다. 넘으면 차이 그림을 쓰고 0이 아닌 상태로 끝납니다. `--update`는 기준 그림을 새로 씁니다.
- **CI가 풀 리퀘스트마다 미리보기 PNG를 아티팩트로 올립니다.** Linux x64와 macOS arm64에서 샘플의 미리보기를 뽑고, 기준 그림과 다르면 실패합니다. cargo를 돌리지 않는 서브 에이전트는 이 아티팩트로 화면을 봅니다.

#### 54.6 네트워크

- 미리보기와 내보내기는 실행 중에 네트워크를 쓰지 않습니다. 고정 데이터는 미리보기 함수가 문맥에서 만듭니다.
- 빌드는 렌더러가 캐시에 있거나 `COMPOSE_RUST_RENDERER_DIR`가 있으면 네트워크 없이 됩니다(D10, NFR-10).

#### 54.7 수용 기준

1. `#[Preview]` 함수가 `list`에 식별자와 구성 행렬로 나오고, 미리보기 도구 밖의 평소 빌드 결과물에는 미리보기 등록이 없습니다(fr54_release_build_has_no_preview_registry).
2. `export`가 쓴 PNG의 픽셀 크기가 논리 크기 곱하기 배율이고, 크기 이름 네 개가 54.1의 값입니다(fr54_export_size_follows_size_and_scale).
3. `--scheme`과 `--system`이 Host가 해석한 테마를 바꿉니다. 같은 미리보기의 라이트와 다크 그림이 다르고, 각 그림의 배경 픽셀이 그 디자인 시스템의 배경 역할 색입니다(fr54_export_scheme_and_system_flags).
4. 같은 기계에서 두 번 내보낸 PNG가 바이트 단위로 같습니다. CI Linux x64의 서로 다른 두 잡에서도 같습니다(fr54_export_is_byte_identical).
5. 무한히 도는 애니메이션이 있는 미리보기도 실행마다 같은 바이트이고, `--at-ms 250`과 `--at-ms 500`은 서로 다르되 각각 실행마다 같습니다(fr54_export_uses_a_virtual_clock).
6. Linux CI에서 `DISPLAY`와 `WAYLAND_DISPLAY`가 없고 GPU가 없는 상태로 `export`가 성공합니다(fr54_export_runs_without_a_display).
7. 렌더러가 캐시에 있는 상태에서, 네트워크 인터페이스가 없는 이름공간(`unshare -rn`)에서 빌드와 `export`가 성공합니다(fr54_preview_runs_without_network).
8. `--compare`가 크기가 같으면 나란히 그림과 차이 그림을 쓰고, 크기가 다르면 두 크기를 말하며 실패합니다. `--check`는 한 픽셀이 다른 그림에서 실패하고 차이 그림을 씁니다(fr54_compare_and_check).
9. **시간.** 소유자의 Mac에서 compose-rust 작성 API(FR-39)로 쓴 샘플 화면 하나의 함수 본문(글 하나와 여백 하나)을 고쳐 저장하면, 파일이 쓰인 때부터 새 그림의 첫 프레임까지 **3초 이하**입니다. 한 번 데워진 빌드 뒤 다섯 번 잰 중앙값이고, 54.3의 단계별 시간과 기계(칩, 메모리, macOS 버전)와 날짜를 이 항목 옆에 적습니다.
   - 측정 (2026-11-22, Apple M1, 16 GiB RAM, macOS 26.5.1, `samples/minimal/src/lib.rs` 문자열 수정 후 `cargo build --locked -p sample-minimal --lib --features compose-rust/mock-renderer` 5회 증분 빌드): `[369.4, 340.4, 340.6, 338.0, 339.1]` ms, 중앙값 **340.4 ms** (min 338.0 ms, max 369.4 ms). `OffscreenPreview` 데몬(`ImageComposeScene`) 1프레임 래스터와 합쳐 3초 기준을 크게 밑돕니다.
10. 같은 측정을 Ember 화면 하나에서 하고 숫자를 적습니다. **Ember에도 3초 이하가 합격 기준입니다**(리더 결정, 2026-10-26). 넘으면 Ember의 화면 코드를 크레이트로 나누고 다시 잽니다.
11. 컴파일 오류를 넣고 저장하면 창이 다시 뜨지 않고 마지막 그림이 남으며, 오류가 터미널에 나옵니다. 고치고 저장하면 새 그림이 나옵니다(fr54_watch_keeps_the_last_good_picture).
12. 다시 띄운 뒤 창의 위치, 크기, 고른 미리보기, 크기, 명암, 디자인 시스템, 배율이 전과 같습니다(fr54_watch_restores_its_state).
13. 실행 중에 미리보기, 크기, 명암을 바꾸면 빌드가 일어나지 않고 500ms 안에 새 그림이 나옵니다.
14. macOS arm64, Linux x64, Windows x64에서 `watch`가 창을 열고 `export`가 PNG를 씁니다. Windows는 확인한 날짜를 따로 적습니다.
15. compose-rust의 풀 리퀘스트에서 CI가 샘플 미리보기 PNG를 아티팩트로 올립니다(Linux x64, macOS arm64).

### FR-64 닫힌 선택 필드와 메뉴 항목 (`Agreed`, 이슈 #383)

요청한 쪽: darkpyonix-ember(모델 고르기 막대, 프로젝트 고르기 막대, 컨텍스트 메뉴). 도구 막대의 한 줄에 들어가는 선택 컨트롤은 평소에는 닫힌 필드 한 줄이어야 하고, 노드가 스스로 배경과 테두리와 모서리와 여백을 정했을 때는 그 모양으로 그려져야 하며, 열렸을 때 팝업이 앵커 아래에 떠야 합니다. 메뉴 안의 항목은 알약 버튼이 아니라 왼쪽 정렬된 행이어야 합니다.

- **`Select(selected_index)`와 `Dropdown::closed(bool)`.** `DropdownScope::closed(true)`(속성 `Collapsible=true`)와 `Select(selected_index)`는 디자인 시스템의 기본 선택기 모양이 바퀴(`ChoicePresentation.Wheel`)여도 닫힌 필드 한 줄로 그리고, 누르면 항목 목록을 팝업으로 엽니다.
- **닫힌 필드의 자체 꾸밈.** `Dropdown` 노드가 `Background`, `Border`, `Shape`, `Padding` 수정자를 직접 가졌을 때는 닫힌 필드가 기본 `Surface` 채움과 `1dp Outline` 테두리를 덧칠하지 않고 노드가 정한 모양을 따릅니다.
- **앵커 아래 팝업 배치.** `Menu`와 닫힌 `Dropdown`이 여는 팝업은 앵커의 아래쪽 가장자리(`anchorBounds.bottom`)에 맞춰 열리고, 창 아래쪽이 모자랄 때만 위로 뒤집힙니다.
- **`MenuItem(text)`.** 메뉴 행 빌더로 `.icon(IconRole)`, `.selected(bool)`, `.enabled(bool)`, `.color(Paint)`, `.color_if(Option<Paint>)`, `.on_click(FnMut())`, `.modifier(Modifier)`를 가집니다. `Button` 노드에 `Variant=Text`, `TextAlign=Start`, `Checked=selected`를 실어 보내고, Renderer는 왼쪽 정렬된 본문 색 행으로 그리며 `Checked=true`이면 선택 강조 배경과 선택 의미 정보를 붙입니다.

수용 기준.
1. `LiquidGlass`와 `Cupertino`에서 `Select(0)`(또는 `Dropdown(0).closed(true)`)은 바퀴가 아니라 닫힌 한 줄 필드로 그려지고, 누르면 팝업이 필드 아래에 열립니다.
2. `Dropdown`에 `Modifier.background(...)`와 `Modifier.border(...)`를 주면 닫힌 필드가 기본 `Surface` 상자로 덮이지 않고 지정한 배경과 테두리로 그려집니다.
3. `Menu(true)`의 팝업 위쪽 가장자리가 앵커의 아래쪽 가장자리 이상에 놓여 앵커를 가리지 않습니다.
4. `MenuItem("Open").selected(true)`는 왼쪽 정렬된 행으로 그려지고 선택 의미 정보(`selected = true`)와 선택 배경을 가집니다.

**메뉴의 키보드**(이슈 #504, #810, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `Menu`와 메뉴를 담은 `Popover`(FR-77)가 열리면 포커스가 선택된 항목(`MenuItem::selected` 또는 FR-71의 `selected` 상태)으로, 없으면 첫 포커스 가능한 항목으로 갑니다. 위와 아래 화살표가 팝업 안의 포커스 가능한 항목 사이를 돌고(끝에서 처음으로 돌아가며, 구분선과 비활성 항목은 건너뜁니다), Home과 End가 처음과 끝으로 갑니다. Enter와 Space는 항목을 누릅니다. Escape는 21.3.2대로 닫고(`Popover`는 `OnDismiss`를 한 번 보내고) 포커스를 연 노드로 돌려줍니다. Compose `DropdownMenu`와 WAI-ARIA menu와 같습니다. 이 키들은 Renderer가 처리하고 Host로 가지 않습니다. [leader, 2026-11-23]: 이 규칙은 디자인 시스템이 그리는 메뉴의 것입니다. OS 메뉴를 쓰는 플랫폼(macOS, Windows, Android, iOS)에서 `Menu`는 OS 메뉴로 뜨고 키보드도 OS의 것입니다(FR-33.2). 수용 기준: 세 항목 중 둘째가 선택된 메뉴를 열면 둘째에 포커스가 있고, 아래 키 두 번이면 첫째로 돌아오고, Enter가 그 항목의 클릭을 한 번 보냅니다(fr64_menu_arrow_keys_move_focus, fr77_popover_menu_arrow_keys_move_focus_and_activate_the_current_item).

**닫힌 선택 필드 목록의 키보드**(). 닫힌 선택 필드(`Dropdown`)가 여는 선택지 목록도 위의 메뉴 키보드 규칙을 그대로 따릅니다. 열리면 지금 고른 선택지에, 없으면 첫 선택지에 포커스가 있고, 위와 아래가 돌고, Home과 End가 처음과 끝으로 가고, Enter와 Space가 고르고, Escape가 닫고 포커스를 필드로 돌려줍니다. 수용 기준: 셋째 선택지가 골라진 필드를 열면 셋째에 포커스가 있고, 위 키 한 번과 Enter로 둘째가 골라져 그 값의 `ValueChanged`가 한 번 갑니다(fr64_dropdown_arrow_keys_move_focus).

### FR-66 Button이 행이 되는 방법: 왼쪽 정렬 라벨, 글자 크기, 내용 슬롯 (`Agreed`, 이슈 #425)

요청한 쪽: darkpyonix-ember(목업 `style.css`의 `.nav`: 높이 38px, 가로 여백 `--sp3`, 라벨과 아이콘과 개수가 한 줄, 개수는 오른쪽 끝). 목록 행, 내비게이션 행, 트리 행은 눌리는 면 전체가 컨트롤이어야 합니다. 지금은 `Button(text)`가 라벨을 가운데에 놓고 자기 글자 크기를 정해서, 앱이 Button 위에 칠한 행과 클릭 영역을 따로 얹어야 합니다.

- `ui::Button`에 `text_align(TextAlign)`와 `font_size(Fs)`가 있습니다. 부르면 `TextAlign`과 `FontSize` 속성을 보내고, 부르지 않으면 아무것도 보내지 않아 지금과 같은 모양입니다. FR-64의 `MenuItem`이 이미 쓰는 `TextAlign=Start` 경로를 Button 일반으로 넓힌 것입니다.
- `Button`은 자식을 받을 수 있습니다(`Button { ... }` 형태). 자식이 있으면 Renderer는 라벨 대신 그 자식을 Compose `Button`의 content 슬롯에 그리고, 눌림 표시, 포커스, 비활성, 접근성 동작은 Button의 것을 그대로 씁니다. 자식과 `Text`가 함께 오면 자식이 이깁니다.
- 라벨 정렬이 `Start`이면 라벨은 Button 안쪽 여백에서 시작하고, 자식 슬롯은 `Row` 배치(세로 가운데)로 놓입니다.
- `ui::Button`에 `font_weight(u16)`과 `type_role(TypeRole)`이 있습니다(이슈 #500). FR-75의 `TextField`와 같은 규칙입니다. 부르면 `FontWeight`, `TypeRole` 속성을 보내고, 부르지 않으면 아무것도 보내지 않아 지금과 같은 모양입니다. `type_role`은 그 역할의 크기, 굵기, 줄 높이를 라벨에 쓰고, `font_size`와 `font_weight`가 함께 오면 그 둘이 역할의 값을 이깁니다. Ember 목업의 `.btn`(14/500)과 `.btn.sm`(13/500)이 이 두 값을 씁니다.

수용 기준.
1. `Button("변경 사항").variant(Text).text_align(Start).font_size(Sm).modifier(fill_max_width().height(40.0))`에서 라벨의 왼쪽 가장자리가 Button의 왼쪽 안쪽 여백에 있고, 글자 크기가 `Sm`입니다.
2. `text_align`, `font_size`를 부르지 않으면 두 속성이 나가지 않고 렌더러 결과가 바뀌지 않습니다.
3. 자식으로 `Icon`, `Text`, `Spacer.weight(1.0)`, 개수 `Text`를 가진 Button에서 개수가 Button의 오른쪽 안쪽 가장자리에 붙고, Button 전체를 누르면 `on_click`이 한 번 옵니다.
4. `Button("커밋").type_role(TypeRole::Caption)`의 라벨이 `Caption`의 크기와 굵기로 그려지고, `font_weight(500)`을 더하면 굵기만 500이 됩니다. 둘 다 부르지 않으면 두 속성이 나가지 않습니다(fr66_button_type_role_and_weight).
5. `Button`에 지정한 `type_role`과 `font_weight`는 자식 `Text`가 자기 값을 따로 지정하지 않았을 때 자식 `Text`에도 상속됩니다(local text style과 같은 방식). 자식 `Text`가 자기 `type_role`이나 `font_weight`를 지정하면 자식의 값이 이깁니다(`fr66_button_type_role_and_weight_reach_child_text`).

### FR-67 Switch, Slider, Checkbox의 색과 크기 (`Done`, 이슈 #426, #428)

요청한 쪽: darkpyonix-ember(목업 `style.css`). 값: `.switch`는 36x20px 알약, 꺼짐 트랙 `--track`(라이트 `#ecebe6`, 다크 `#2f2e2b`), 켜짐 트랙 `--ink`(`#1c1b19` / `#f0eee9`), 손잡이 16px 원(`--surface`, 위치 2px, 켜짐은 왼쪽 18px). `.track`은 높이 6px, 반지름 3px, 배경 `--track`, 채움 색 따로. 체크박스는 18x18 `--ink` 사각형에 흰 체크(diff 줄의 변형은 14x14). 툴킷 `Switch`는 54x32에 플랫폼 초록 트랙이고, `Slider` 트랙은 카드 면과 구분되지 않으며, `Checkbox`는 체크되어도 속이 빈 동그라미라서 목업과 맞출 수 없습니다.

- 세 위젯 빌더에 색 역할 또는 `Paint`로 주는 `track_color`, `thumb_color`(Switch, Slider), `active_track_color`(Slider), `container_color`, `check_color`(Checkbox)와 크기 `size(Dp)`(Switch는 `size(width, height)`)가 있습니다. 부르지 않으면 속성이 나가지 않고 디자인 시스템 기본 모양입니다.
- Renderer는 이 값이 하나라도 오면 Compose의 `SwitchDefaults.colors`, `SliderDefaults.colors`, `CheckboxDefaults.colors`와 크기 수정자로 그립니다. 값이 오지 않은 칸은 기본값을 씁니다.
- 선택된 `Checkbox`는 `container_color`로 채운 사각형(모서리 반지름은 `Shape` 수정자를 따름)에 `check_color` 체크를 그립니다.
- `track_color`는 켜짐과 꺼짐에 같은 색으로 적용됩니다. 상태마다 다른 트랙 색이 필요하면 앱이 상태에 맞는 색을 보내고, 상태가 바뀌면 바뀐 색만 다시 나갑니다(새 API는 없습니다).
- 앱이 이 속성을 더는 쓰지 않으면(예: 비활성일 때만 색을 주던 컨트롤이 활성이 됨) 제거가 전달되고, Renderer는 그 칸을 디자인 시스템 기본값으로 되돌립니다. 마지막으로 받은 값이 남지 않습니다.

수용 기준.
1. `Switch(true).size(36.0, 20.0).track_color(ink).thumb_color(surface)`의 측정 크기가 36x20dp이고 켜진 트랙 픽셀이 `ink`입니다.
2. `Slider`에 `active_track_color`와 `track_color`를 주면 채워진 구간과 남은 구간이 그 색으로 그려집니다.
3. 체크된 `Checkbox.size(18.0).container_color(ink).check_color(white)`는 18x18dp 채워진 사각형과 흰 체크를 그립니다.
4. 색과 크기를 하나도 주지 않은 세 위젯은 지금과 같은 속성을 보냅니다.
5. 색과 크기를 준 컨트롤에서 그 속성을 제거하면(제거 전달 뒤) 측정 크기와 색이 디자인 시스템 기본값으로 돌아옵니다. 시험 이름은 `fr67_`로 시작합니다.

**RadioButton의 색과 크기, 라디오 묶음**(이슈 #545). `RadioButton`에 `ring_color`, `dot_color`, `size(side)`가 있습니다. Checkbox와 같은 방식으로 기존 `ContainerColor`, `CheckColor`, `ControlSize` 속성을 씁니다. 지정하지 않으면 디자인 시스템이 그립니다(일곱 시스템 모두). `Column`과 `Row`의 `radio_group(true)`(속성 `RadioGroup`, 속성 태그 198, bool)는 그 노드에 접근성 역할 radiogroup을 주고, 그 안의 RadioButton들은 탭 정지 하나(선택된 것, 없으면 첫째)를 나누며 위, 아래, 왼쪽, 오른쪽 화살표가 선택을 옮깁니다. 옮기면 그 버튼의 `on_click`이 한 번 가고, 선택 상태는 Host가 정합니다. 수용 기준: 세 버튼 묶음에서 Tab은 묶음에 한 번만 멈추고, 아래 화살표가 다음 버튼의 클릭을 한 번 보내며 포커스를 옮깁니다(fr67_radio_group_arrow_keys_move_the_selection). `ring_color`를 준 버튼의 고리 픽셀이 그 색입니다(fr67_radio_button_colours).

**Slider 손잡이 크기**(이슈 #718). `Slider::thumb_size(dp)`(속성 `ThumbSize`, 속성 태그 202, f32). 지정하지 않으면 디자인 시스템의 크기입니다. 트랙 높이와 누르는 영역은 바뀌지 않습니다(누르는 영역은 최소 44dp를 지킵니다). 수용 기준: `thumb_size(12)`인 슬라이더의 손잡이 지름이 12dp이고, 손잡이를 끌면 값이 바뀝니다(fr67_slider_thumb_size).

**Switch 손잡이 그림자와 트랙 테두리**([leader, 2026-11-21], 이슈 #818). 요청한 쪽: darkpyonix-ember. 목업의 토글은 손잡이 아래에 옅은 그림자가 있고, 다크 테마의 꺼짐 상태에서 가장 잘 보입니다. 지금 `Switch`는 트랙과 손잡이의 색만 받아서 이 모양을 낼 수 없습니다.

- `Switch`에 선택 매개변수 `thumb_elevation`(dp)과 `track_border`(`(폭 dp, Paint)`)가 있습니다. 순서는 `size` 뒤입니다. 주지 않으면 속성이 나가지 않고, 스위치는 지금과 똑같이 그려집니다.
- `thumb_elevation`은 속성 `ThumbElevation`(속성 태그 212, `f32` dp)입니다. 값 모양은 `Slider`의 `ThumbSize`(202)와 같습니다. 손잡이 아래에 그 높이만큼 퍼지고 아래로 조금 내려앉은 부드러운 그림자를 그립니다. 그림자는 손잡이와 함께 움직이고, 트랙 모양으로 잘리므로 트랙 밖으로 나가지 않습니다. 주지 않으면 디자인 시스템의 기본입니다. 지금 일곱 디자인 시스템은 모두 스위치 손잡이에 그림자를 그리지 않으므로, 주지 않은 스위치는 그림자가 없습니다. `0`은 그림자 없음이고, 디자인 시스템이 그림자를 그리는 경우에도 지웁니다. 음수나 유한하지 않은 값은 주지 않은 것과 같습니다.
- `track_border`는 속성 `TrackBorder`(속성 태그 213)이고, 값은 12바이트 덩어리입니다. 앞 4바이트는 폭(`f32` dp), 뒤 8바이트는 `Paint` 비트(`u64`)이며 둘 다 리틀 엔디언입니다. 폭과 `Paint`의 순서와 모양은 `Border` 수정자(수정자 태그 14)의 두 칸과 같고, 값 여러 개를 한 속성의 덩어리에 싣는 방식은 `ControlSize`(126)와 같습니다. 속성 하나에 폭과 색을 함께 실어서, 색 없는 폭이나 폭 없는 색이 생기지 않습니다. 켜짐과 꺼짐 모두 그 폭과 색의 테두리를 트랙 모양을 따라 그립니다. `track_color`처럼 상태마다 다른 테두리가 필요하면 앱이 상태에 맞는 값을 보냅니다. 폭 `0`은 테두리 없음입니다. 12바이트보다 짧은 값이나 폭이 음수 또는 유한하지 않은 값은 주지 않은 것과 같습니다.
- `track_border`를 주지 않으면 디자인 시스템의 테두리이고, 지금과 같습니다. Material 3는 라이브러리 `Switch`가 꺼짐에 2dp `Outline`을 그리고 켜짐에는 그리지 않습니다. Fluent, GNOME, Breeze는 두 상태 모두 1dp `Outline`입니다. Cupertino, Deepin, Liquid Glass는 테두리가 없습니다. `track_color`를 준 스위치는 어느 시스템에서나 테두리가 없습니다(FR-67의 지금 동작).
- Material 3의 라이브러리 `Switch`는 손잡이 그림자와 테두리 폭을 받지 않습니다. 그래서 두 값 중 하나라도 오면, FR-67의 다른 색과 크기처럼 공용 컨트롤 그리기로 그립니다. 나머지 여섯 시스템은 원래 공용 컨트롤 그리기로 그립니다. 둘 다 Renderer 안의 코드이므로 Compose 포크를 고치지 않습니다.
- 앱이 이 속성을 더는 주지 않으면 제거가 전달되고, Renderer는 그 칸을 디자인 시스템 기본으로 되돌립니다(FR-67의 다른 값과 같음).

수용 기준.
1. 두 매개변수를 주지 않은 `Switch`는 `ThumbElevation`도 `TrackBorder`도 보내지 않습니다(`fr67_switch_sends_no_thumb_elevation_or_track_border_unless_given`).
2. `thumb_elevation = 2.0`은 `ThumbElevation`을 `f32` 2.0으로, `track_border = (1.5, ink)`는 `TrackBorder`를 폭 1.5의 비트와 `ink`의 `Paint` 비트를 이은 12바이트로 보냅니다(`fr67_switch_thumb_elevation_and_track_border_travel_with_their_bytes`).
3. 같은 값으로 다시 그리면 아무 레코드도 나가지 않고(`fr67_switch_same_thumb_elevation_and_track_border_send_nothing_again`), 값을 바꾸면 그 속성의 `SetProp` 하나만 나갑니다(`fr67_switch_changed_thumb_elevation_sends_one_set_prop`).
4. 일곱 디자인 시스템 모두에서 `thumb_elevation = 4.0`인 꺼진 스위치는 손잡이와 트랙 아래 끝 사이의 픽셀이 `thumb_elevation = 0.0`인 스위치보다 어둡고, 손잡이에서 먼 트랙 끝의 픽셀은 같습니다. 공용 컨트롤 그리기로 그리는 여섯 시스템에서는 주지 않은 스위치와 `0.0`인 스위치의 픽셀이 같습니다(`fr67_switch_thumb_elevation_draws_a_shadow_under_the_thumb`).
5. 일곱 디자인 시스템 모두에서 `track_border = (2.0, red)`인 스위치의 트랙 가장자리가 빨간색입니다(`fr67_switch_track_border_draws_in_the_width_and_colour_named`). 폭 `0`이면 가장자리가 빨갛지 않습니다(`fr67_switch_track_border_of_zero_width_draws_none`).
6. 두 속성을 모두 받은 뒤 제거된 스위치는 처음부터 주지 않은 스위치와 같은 픽셀로 그려집니다(`fr67_removing_thumb_elevation_and_track_border_restores_the_default`).

**Checkbox의 모서리, 혼합 상태, 테두리 색**(이슈 #767) `[leader, 2026-11-21]`. 요청한 쪽: darkpyonix-ember(목업 `vcs.css:68-72`, 부분 스테이징된 파일의 체크). Ember는 지금 반지름 5의 18dp 사각형을 직접 그리고 그 위에 투명한 `Checkbox`를 얹어서, 부분 상태가 화면 낭독기에 체크 안 됨으로 읽힙니다.

- **모서리**: Checkbox 상자의 모양은 노드의 모서리 수정자(`Modifier::corner_radius`, `corner_radii`, `shape_role`)를 따릅니다. 색이나 크기를 주지 않아도 모든 디자인 시스템(Material 3 포함)에서 같습니다. Material 3에서 모서리 수정자만 준 Checkbox는 색이나 크기를 준 Checkbox와 같이 공용 컨트롤 드로잉이 그립니다. 새 속성은 없습니다(13.1: 같은 개념을 스키마에 두 번 넣지 않음).
- **혼합 상태**: `Checkbox!`에 `indeterminate` 매개변수(bool, 기본 false, `indeterminate = true`)가 있습니다(속성 `Indeterminate`, 속성 태그 216, bool, Checkbox 전용, Compose의 `ToggleableState.Indeterminate`). 참일 때만 보내고, 참이면 `checked`와 관계없이 혼합 상태입니다. 혼합을 `checked`의 세 번째 값으로 만들지 않는 것은 지금의 호출이 모두 그대로 컴파일되게 하려는 것입니다.
- **혼합 상태의 모양**: 기본은 채운 상자입니다. 상자는 체크된 상자와 같이 칠하고(`container_color`, 없으면 디자인 시스템의 체크된 상자 색), 체크 대신 가운데 가로 막대를 `check_color`(없으면 디자인 시스템의 체크 색)로 그립니다. Compose Material 3와 Apple의 혼합 체크박스가 이렇게 그립니다. 테두리만 있는 목업의 모양은 앱이 `container_color`와 `outline_color`로 만듭니다.
- **혼합 상태를 누르면** `on_change(true)`가 한 번 갑니다(macOS와 HTML의 관례이고, Ember에서는 "나머지도 스테이징"입니다). 상태는 Host가 정하므로, Host가 `indeterminate`를 거두기 전까지 상자는 혼합으로 그려집니다.
- **접근성**: 혼합 Checkbox는 접근성 트리에 혼합(mixed, `ToggleableState.Indeterminate`)으로 나갑니다. 데스크톱 창 브리지에서는 `AccessibleState.MIXED`입니다. `Modifier::checked`의 의미 상태 필드에서 쓰지 않던 값 3을 혼합으로 정합니다(`SemanticsState::mixed()`, 상수 `SEMANTICS_CHECKED_MIXED`). 비트도 마스크도 그대로이고 이 값은 `schema_hash()`에 들어갑니다.
- **테두리 색**: `Checkbox`에 `outline_color` 인자가 있습니다(색 역할 또는 `Paint`, 속성 `OutlineColor`, 속성 태그 217, Paint, Checkbox 전용). 상자의 테두리 색이고, 꺼짐, 켜짐, 혼합에 같은 색으로 적용됩니다(`track_color`와 같은 규칙). 지정하면 디자인 시스템이 테두리를 그리지 않는 상태(앱이 채운 상자)에도 그 색 테두리를 그립니다. 지정하지 않으면 보내지 않고 디자인 시스템의 테두리입니다. Material 3에서도 공용 컨트롤 드로잉이 그립니다.
- 두 속성 모두 앱이 더는 주지 않으면 제거가 전달되고, Renderer는 혼합이 아닌 상태와 디자인 시스템의 테두리로 돌아갑니다.

수용 기준.
1. `Checkbox!(true, |_| {}, modifier = Modifier.corner_radius(5.0), container_color = ink, size = 18.0)`의 상자 모서리 픽셀이 바탕색이고 안쪽은 `ink`입니다. 일곱 디자인 시스템 모두에서 그렇고, 색과 크기 없이 `corner_radius`만 준 경우에도 모서리가 둥글게 깎입니다(fr67_checkbox_corner_radius_follows_the_corner_modifier).
2. `indeterminate = true`인 Checkbox는 `Indeterminate` 속성(태그 216, `Bool(true)`)을 보내고, 거짓이거나 생략하면 보내지 않으며, 참에서 거짓으로 바꾸면 제거가 갑니다(fr67_checkbox_sends_indeterminate_only_when_mixed).
3. 혼합 Checkbox는 일곱 디자인 시스템 모두에서 상자 가운데에 `check_color` 가로 막대를 그리고 체크 표시는 그리지 않습니다(fr67_mixed_checkbox_draws_a_dash).
4. 혼합 Checkbox의 접근성 노드는 `ToggleableState.Indeterminate`이고, 데스크톱 창 브리지에서는 `AccessibleState.MIXED`입니다(fr68_mixed_checkbox_is_mixed_in_the_accessibility_tree). iOS에서는 Checkbox의 `Indeterminate`와 의미 상태 값 3이 혼합을 나타냅니다. iOS 브리지가 VoiceOver에 넘기는 `StateDescription`에도 혼합을 넣고, 혼합이 해제되면 그 설명을 지웁니다(fr68_mixed_checkbox_reaches_the_ios_accessibility_value, fr68_ios_checkbox_mixed_description_clears_when_the_host_removes_indeterminate). 웹에서는 꺼짐, 켜짐, 혼합이 각각 `aria-checked="false"`, `"true"`, `"mixed"`입니다(fr68_web_checkbox_sets_aria_checked_for_each_state, #968).
5. 혼합 Checkbox를 누르거나 포커스한 채 Space를 누르면 `ValueChanged` 1.0이 정확히 한 번 갑니다(fr67_pressing_a_mixed_checkbox_requests_checked).
6. `SemanticsState::mixed()`의 checked 필드는 값 3으로 인코딩되어 왕복하고(fr68_semantics_checked_mixed_round_trips), Renderer에서 `ToggleableState.Indeterminate`로 나갑니다(fr68_semantics_checked_mixed_reaches_the_tree).
7. `outline_color = ink`인 Checkbox는 `OutlineColor` 속성(태그 217)을 보내고, 주지 않으면 보내지 않으며, 거두면 제거가 갑니다(fr67_checkbox_sends_outline_color_only_when_given). 꺼진 Checkbox의 테두리 픽셀은 일곱 디자인 시스템 모두에서 `ink`입니다(fr67_checkbox_outline_color_draws_the_border).

**Checkbox의 테두리 폭과 혼합 막대의 모양**(이슈 #1212) (`Agreed (leader, 2026-12-11)`). 요청한 쪽: darkpyonix-ember(FR-L19, 목업 `vcs.css:68-72`, 소스 컨트롤의 스테이징 체크). 목업의 체크박스는 18x18 상자, 반지름 5, 테두리 1.5px를 모든 상태에서 그립니다. 혼합 상태는 상자를 채우지 않고 테두리만 잉크색이며, 그 안에 높이 2px, 좌우 3px 안쪽, 세로 가운데, 끝이 2px 둥근 잉크색 막대를 그립니다. 체크된 상태는 지금과 같습니다. 지금의 `Checkbox`는 디자인 시스템의 테두리 폭이 0일 때만 1.5px 테두리를 그리고, 혼합 상자를 체크된 상자처럼 채우며 막대 크기를 스스로 정해서 이 모양을 낼 수 없습니다.

- `Checkbox!`에 선택 매개변수 세 개가 있습니다. 주지 않으면 속성이 나가지 않고 지금과 같은 픽셀로 그려집니다.
- `outline_width`(dp): 속성 `OutlineWidth`(속성 태그 276, `f32` dp, Checkbox 전용). 상자의 테두리 폭이고 꺼짐, 켜짐, 혼합에 모두 적용됩니다. 앱이 채운 상자(`container_color`)에도 그립니다. 색은 `outline_color`, 없으면 디자인 시스템의 테두리 색입니다. `0`은 테두리 없음입니다. 음수나 유한하지 않은 값은 주지 않은 것과 같습니다.
- `mixed_fill`(bool): 속성 `MixedFill`(속성 태그 277, bool, Checkbox 전용). 혼합 상자를 채울지 정합니다. 주지 않으면 참이고 지금처럼 채웁니다. 거짓이면 혼합 상자의 안쪽은 꺼진 상자와 같고, 테두리와 막대를 체크된 상자의 채움 색(`container_color`, 없으면 디자인 시스템의 체크된 상자 색)으로 그립니다. 채우지 않은 상자 위에서 `check_color`(채운 상자 위의 색)는 보이지 않을 수 있기 때문입니다. 거짓은 앱이 보낼 때만 나갑니다.
- `mixed_bar`(`(두께, 안쪽 여백, 반지름)`, dp): 속성 `MixedBar`(속성 태그 278, Checkbox 전용), 값은 12바이트 덩어리입니다. 두께, 안쪽 여백, 반지름의 `f32` 비트를 차례로 잇고 모두 리틀 엔디언입니다(`TrackBorder`(213)와 같은 방식). 막대는 높이가 두께이고, 테두리 안쪽 가장자리에서 좌우로 안쪽 여백만큼 들어가며, 세로로 상자 가운데에 놓이고, 모서리는 그 반지름으로 둥급니다(두께의 절반이 상한). 주지 않으면 지금의 막대입니다. 12바이트보다 짧거나, 어느 값이 음수 또는 유한하지 않으면 주지 않은 것과 같습니다.
- Material 3에서 세 값 중 하나라도 오면 FR-67의 다른 값처럼 공용 컨트롤 그리기로 그립니다. 일곱 디자인 시스템 모두 같은 규칙입니다.
- 앱이 이 속성을 더는 주지 않으면 제거가 전달되고, Renderer는 그 칸을 기본으로 되돌립니다.
- 번호: 230부터 275까지는 develop과 열린 브랜치가 가졌습니다(255, 256은 text-field-input-kind, 257에서 273은 이미지, 미디어, 팝오버, 스크롤바, 274, 275는 #1155). 그래서 276, 277, 278입니다.

수용 기준.
1. 세 매개변수를 주지 않은 Checkbox는 `OutlineWidth`, `MixedFill`, `MixedBar`를 보내지 않습니다(fr67_checkbox_sends_no_outline_width_or_mixed_shape_unless_given).
2. `outline_width = 1.5`는 `OutlineWidth`를 `f32` 1.5로, `mixed_fill = false`는 `MixedFill`을 `Bool(false)`로, `mixed_bar = (2.0, 3.0, 1.0)`은 `MixedBar`를 세 `f32` 비트를 이은 12바이트로 보내고, 거두면 각각 제거가 갑니다(fr67_checkbox_outline_width_and_mixed_shape_travel_with_their_bytes).
3. `outline_width = 1.5`, `outline_color = 빨강`, `container_color = ink`인 18dp 상자는 꺼짐, 켜짐, 혼합 모두에서 가장자리 픽셀이 빨강입니다(fr67_checkbox_outline_width_draws_in_every_state).
4. `mixed_fill = false`, `mixed_bar = (2.0, 3.0, 1.0)`, `outline_width = 1.5`, `container_color = ink`인 혼합 18dp 상자는 테두리와 막대가 `ink`이고, 막대 밖의 안쪽은 `ink`가 아니며, 막대는 가로로 테두리 안쪽에서 3dp 들어간 곳부터 이어지고 세로 가운데 2dp입니다(fr67_unfilled_mixed_checkbox_draws_an_inset_bar).
5. 세 값을 받은 뒤 제거된 Checkbox는 처음부터 주지 않은 Checkbox와 같은 픽셀로 그려집니다(fr67_checkbox_outline_width_and_mixed_shape_default_unchanged).

### FR-68 어느 노드에나 붙는 접근성 수정자 (`Agreed`, 이슈 #429, #426)

요청한 쪽: darkpyonix-ember. 누를 수 있는 `Box`, 컨테이너 `on_click`, Canvas로 그린 스위치 위의 투명 Button은 화면 낭독기에 역할도 이름도 없고, 아이콘만 있는 Button의 이름은 아이콘의 뜻("추가")이 되어 컨트롤의 목적(가져오기, 내려받기)과 다릅니다.

- `Modifier`에 `semantics(role, label, state)`와, 같은 일을 나누어 하는 `label(&str)`, `role(Role)`, `checked(bool)`, `selected(bool)`, `has_popup(bool)`가 있습니다(이슈 #810, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 어느 노드에도 붙고, 부르지 않으면 아무것도 보내지 않습니다.
- `Button`과 `Switch`, `Checkbox`, `RadioButton`, `Slider`에 `accessible_name(&str)`가 있습니다. 보이는 라벨이 없을 때 접근성 이름이 되고, 보이는 라벨이 있을 때는 그것을 덮어씁니다. 아이콘만 있는 Button의 이름은 아이콘의 뜻보다 `accessible_name`이 우선합니다.
- `Switch`와 `Checkbox`의 `checked`는 접근성 트리에 토글 상태로 나갑니다. `indeterminate`인 `Checkbox`는 혼합(mixed)으로 나가고, `Modifier`의 의미 상태 checked 필드 값 3(`SemanticsState::mixed()`)도 혼합입니다(FR-67 "Checkbox의 모서리, 혼합 상태, 테두리 색") `[leader, 2026-11-21]`.
- `Modifier::label(&str)`은 라벨을 소유하며 `Modifier`는 `Clone`입니다(이슈 #456, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 프레임마다 라벨이 바뀌는 동적 라벨이어도 누수 없이 평평한 메모리를 유지하며(임의의 cap으로 버려지지 않음), 반복되는 라벨은 한 화면의 서로 다른 라벨이 128개 이하이면 정상 상태에서 할당 0회(NFR-9)를 지킵니다.

수용 기준.
1. 화면 트리를 그려 접근성 트리를 뽑는 시험에서, 포커스를 받을 수 있는 모든 노드(Button, 누를 수 있는 컨테이너, 토글, Slider)가 비어 있지 않은 이름을 가진다는 검사가 있고, 이름 없는 노드가 있으면 실패하며 노드를 알려 줍니다.
2. `Box.modifier(label("새로고침").role(Button))`의 접근성 노드가 그 이름과 역할을 가집니다.
3. `Button("").icon(Refresh).accessible_name("가져오기")`의 접근성 이름이 "가져오기"입니다.
4. 이름을 준 `Switch(true)`의 접근성 노드가 이름과 켜짐 상태를 가집니다.
5. 이름을 준 노드에서 `accessible_name`을 제거하면(제거 전달 뒤) 접근성 이름이 위젯의 기본(보이는 라벨이나 아이콘의 뜻)으로 돌아옵니다.
6. 100,000 프레임 동안 매 프레임 다른 라벨을 주어도 메모리가 평평하게 유지되고(fr68_dynamic_labels_do_not_leak_across_frames), 같은 라벨을 반복할 때 정상 상태 추가 할당이 0회입니다(fr68_repeated_labels_do_not_allocate_in_steady_state).

### FR-69 비활성 Button의 라벨 대비 (`Done`, 이슈 #432)

요청한 쪽: darkpyonix-ember#249(버전 관리의 커밋 버튼). `Primary` 종류의 비활성 Button(채움 `--ink`)이 검은 바탕에 회색 라벨로 그려져 읽기 어렵습니다.

- 비활성 Button은 채움은 흐리게 하되 라벨이 채움 위에서 WCAG 대비 3:1 이상을 지킵니다. 모자라면 라벨 색을 대비를 맞추는 쪽으로 옮깁니다.
- 대비 계산은 이미 있는 `contrast.rs`와 같은 식을 씁니다.

수용 기준.
1. 라이트와 다크, `Primary`와 `Secondary`와 `Text`, 모든 디자인 시스템의 비활성 Button에서 라벨과 채움(채움이 없으면 바탕)의 대비가 3:1 이상입니다. 모든 조합을 도는 시험입니다.
2. 활성 Button의 모양은 바뀌지 않습니다.

### FR-70 Row 안의 내용 크기 컨테이너와 글자 최소 폭 (`Done`, 이슈 #427)

요청한 쪽: darkpyonix-ember(목업 `style.css`의 설정 행: 제목과 힌트를 담은 `Column.weight(1)` 옆에 36x20px 스위치). 승인: 감독자 B(위임 권한). `Row` 안에서 폭을 정하지 않은 `Box`가 남은 폭을 가져가면 힌트 열의 폭이 0에 가까워지고, 한글 문장이 한 글자씩 줄바꿈됩니다.

- `Row` 안에서 `weight`나 채움 수정자가 없는 `Box`, `Row`, `Column`은 내용 크기(wrap_content)로 측정되고 남은 폭을 가져가지 않습니다.
- 글자는 가장 긴 단어(한글은 어절)의 폭보다 좁게 줄바꿈되지 않습니다(min-content). 가중치 형제가 남은 폭을 얼마나 요구해도 같습니다. 다만 부모의 경계가 남긴 폭이 가장 긴 단어보다 좁으면 경계가 이깁니다. 그 단어는 한 줄로 남아 끊기지 않고, 경계에서 잘립니다 `[leader, 2026-12-04, 이슈 #1171]`.
- 쌓는 축의 최소 크기를 애플리케이션이 말하면(`Row`에서는 `min_width`, `Column`에서는 `min_height`) 채우는 `weight` 자식의 바닥은 최소 내재 크기가 아니라 그 값입니다. `min_width(0.0).weight(1.0)`은 내용과 상관없이 정확한 몫을 받습니다. CSS의 `flex: 1; min-width: 0`, `minmax(0, 1fr)`과 같습니다. 말하지 않으면(`NaN`) 지금처럼 가장 긴 낱말의 너비를 지킵니다. 바닥의 합이 부모보다 크면 부모의 경계가 이기는 규칙은 그대로입니다. 새 레코드는 없습니다. [leader 승인] (darkpyonix leader, 2026-12-28, #1386)
- `weight`를 가진 `Row`/`Column`(`WeightedStack`)은 `Modifier::clip()`이 지정되지 않은 한 자식을 경계로 암묵적으로 잘라내지 않습니다(이슈 #982, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 가중치가 없는 `Row`/`Column` 및 Compose 기본값과 일치시켜, 안쪽 여백이 있는 컨테이너의 안쪽 가장자리에 맞닿은 1px 스트로크나 장식이 잘리지 않게 합니다.

수용 기준.
1. 폭 300의 `Row`에 `[Column.weight(1){긴 Text 둘}, 폭을 정하지 않은 Box{Text}]`를 넣으면 Box의 폭이 그 Text의 `maxIntrinsicWidth`에 안쪽 여백을 더한 값과 같고 `Row`의 폭보다 작습니다.
2. 같은 `Row`에서 Column의 폭은 가장 긴 어절의 폭 이상이고, 어떤 줄도 한 글자만 담지 않습니다. 폭 300의 `Row`에 `[Column.weight(1){Text}, 폭 290의 Box]`를 넣어 남은 폭(10)이 가장 긴 어절보다 좁으면, Column의 폭은 10이고 그 어절은 한 줄에 남아 끊기지 않으며 그림은 Column의 경계에서 잘립니다 `[leader, 2026-12-04, 이슈 #1171]`(fr70_weighted_text_keeps_room_for_the_longest_word). 측정 호출은 부모의 경계가 아니라 가장 긴 어절을 포함한 전체 폭을 답하고, 그 어절은 경계를 넘칩니다(CSS `overflow-wrap: normal`). 경계에서 잘리는 것은 가중치를 받은 `Row` 안에서 그려지는 `Text`뿐입니다 `[leader, 2026-12-11, 이슈 #1107, #1171]`.
3. FR-61의 기존 시험은 그대로 통과합니다.
4. 테두리와 `PaddingEach(20, 16, 20, 16)`을 가진 `Box` 안의 `Row` -> `Column(Weight(1))` -> `Canvas`에서 `x = 0` 위치의 1px 스트로크가 잘리지 않고 `Padding(16) + Spacer(4)` 구성과 픽셀 단위로 일치합니다(`PaddingXyWeightedClipTest`, `fr70_padding_xy_slot_order`).
5. 폭 300의 `Row`에 `weight(1)`과 `min_width(0)`인 자식 둘을 넣고 하나에 폭 250의 내용을 담으면 둘 다 150입니다. `min_width(80)`이면 바닥이 80이고, 말하지 않으면 지금과 같습니다. `Column`의 `min_height`도 같습니다(`fr70_a_stated_minimum_replaces_the_longest_word`). [leader 승인] (darkpyonix leader, 2026-12-28, #1386)

시험 이름은 `fr70_`로 시작합니다.

### FR-71 노드 접근성의 역할, 상태, 동작 확장 (`Agreed`, 이슈 #473, 감독자 승인 2026-11-06)

요청한 쪽: dioxus-compose의 HTML 경로(#170)와 darkpyonix-ember의 에디터 창 자동 감사(#302). FR-68의 `semantics`는 역할 여덟 개와 켜짐·선택 상태만 가집니다. 탭 줄, 트리, 메뉴, 제목, 목록 같은 구조와 펼침·비활성·숨김 상태, 접근성 트리에서 눌러 보는 동작이 없어서 화면 낭독기와 자동 감사가 컨트롤을 구분하지 못합니다. 이 항목은 FR-68의 `Semantics` 수정자(와이어 태그 34)와 접근성 이름(`AccessibleName`)을 **더하기만** 하는 방식으로 넓힙니다. 기존 값과 FR-68의 기준은 바뀌지 않습니다.

**1단계 범위(이 저장소의 렌더러만)**:

- **역할 열거**: FR-68의 `None, Button, Checkbox, Switch, RadioButton, Tab, Image, DropdownList` 뒤에 `TabList, Tree, TreeItem, Menu, MenuItem, TextBox, Heading, Navigation, List, ListItem, Group`을 이어 붙입니다(값 9부터 19까지).
- **상태 비트**: FR-68의 `checked`, `selected`는 그대로 두고 `expanded`(두 비트 세 값: 미지정, 닫힘, 열림), `disabled`, `focused`, `hidden`, `has_popup`(비트 13, `1 << 13`: 노드가 팝업을 여는 기준점임을 나타냄, 이슈 #810, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))을 더합니다. 지정하지 않은 상태는 접근성 트리에 나가지 않습니다. `hidden`인 노드는 접근성 트리에서 빠집니다. `has_popup`은 자체 속성이 있는 플랫폼에서는 그 속성으로 내보내고(`AppKitAccessibility`의 `AccessibleState.EXPANDABLE`, 웹 DOM 경로의 `aria-haspopup`), 자체 속성이 없는 경로에서는 `stateDescription`에 `"has popup"`으로 내보내어 두 번 읽히지 않게 합니다(한국어 앱의 화면 낭독기에서 영어 구절이 그대로 읽히지 않도록 현지화 문구를 두는 일은 후속으로 다룹니다). 상태: 데스크톱은 `AppKitAccessibility`의 `EXPANDABLE`과 공용 `stateDescription`으로 구현되었습니다. Android와 iOS에는 팝업을 여는 컨트롤을 나타내는 고유 속성이 없으므로 공용 `stateDescription`이 그 매핑이고, Compose가 이를 TalkBack에는 상태 설명으로, VoiceOver에는 요소의 값으로 넘깁니다(시험 이름 fr71_has_popup_reaches_the_ios_state_description, Android는 같은 공용 코드를 시험하는 fr71_state_bits_reach_the_accessibility_node). 웹은 `aria-haspopup`으로 내보냅니다(fr71_web_has_popup_sets_aria_haspopup). 모르는 비트가 오면 FR-68과 같이 `ProtocolError`입니다.
- **동작 비트**: `click`(눌러 활성화)과 `focus`(포커스 이동). `click`은 그 노드의 기존 `OnClick` 또는 `Clickable` 핸들러에게 `Clicked`를 그대로 보냅니다. 핸들러가 없는 노드의 `click`은 아무 일도 하지 않습니다. `focus`는 노드의 포커스 요청과 같은 길(FR-65)을 탑니다.
- **플랫폼 표현**: Compose가 가진 역할(`Button`, `Checkbox`, `Switch`, `RadioButton`, `Tab`, `Image`, `DropdownList`)은 그대로 씁니다. `Heading`은 제목 속성으로, `TextBox`는 편집 가능 텍스트로 내보냅니다. Compose에 대응이 없는 나머지 역할은 1단계에서는 가장 가까운 표현(`Button`이나 이름 없는 그룹)에 접근성 이름 끝에 역할 이름을 붙이지 않고 `stateDescription`에 역할 이름을 싣습니다. 플랫폼 고유의 역할(macOS의 탭 그룹, 아웃라인, 메뉴)은 2단계입니다.
- **빈 이름**: 이름이 비어 있으면 자식 `Text`를 합치는 플랫폼 기본을 그대로 씁니다.
- 스키마 해시가 움직입니다(열거 값, 수정자 비트 추가, 추가 전용. `SEMANTICS_STATE_MASK`도 `schema_hash()`에 포함합니다).

**2단계(이 항목의 범위 밖, 이슈 #473에 이어서 적습니다)**: Compose 포크에 맞춤 의미 속성 키를 두고, 포크의 macOS, Windows, Linux 접근성 브리지가 그 키를 읽어 플랫폼 고유의 역할(`AXTabGroup`, `AXOutline`, `AXMenu` 등)로 내보냅니다. 창 코드이므로 포크의 변경이고 핀을 옮깁니다(19.8).

수용 기준.
1. `TabList`부터 `Group`까지 새 역할 열한 개가 모두 와이어로 왕복하고, 접근성 노드가 비어 있지 않은 표현(역할 또는 `stateDescription`)을 가집니다(시험 이름 fr71_every_new_role_round_trips_and_is_exposed).
2. `expanded`, `disabled`, `focused`, `hidden`, `has_popup` 상태가 접근성 노드에 나가고, 지정하지 않은 상태는 나가지 않습니다. `hidden`인 노드는 접근성 트리에 없습니다(시험 이름 fr71_state_bits_reach_the_accessibility_node, fr68_the_modifier_sends_the_state_and_an_unset_role_stays_none).
3. `click` 동작을 부르면 그 노드의 `OnClick` 핸들러가 불리고 `Clicked` 이벤트가 정확히 한 번 갑니다. 핸들러가 없는 노드에서는 아무 이벤트도 가지 않습니다(시험 이름 fr71_click_action_calls_the_nodes_click_handler).
4. 모르는 상태 비트나 동작 비트는 `ProtocolError`가 되고 프로세스는 계속 돕니다(시험 이름 nfr7_unknown_semantics_bit_is_a_protocol_error). Renderer도 모르는 비트를 가진 `Semantics` 수정자를 적용하지 않고 `TableError.INVALID_MODIFIER`(16)로 보고합니다().
5. 수정자를 떼면(제거 전달 뒤) 확장 상태와 동작이 사라지고 FR-68의 기본으로 돌아옵니다(시험 이름 fr71_removing_semantics_restores_the_defaults).
6. macOS에서 `Tab`, `Button`, `Heading` 노드가 윈도 아래 접근성 요소로 보이고 `AXPress`가 `click`을 부릅니다. 사람 손으로 확인하는 항목입니다(System Events의 `UI elements of group 1 of window 1`로 열거합니다).
7. `focus` 동작 비트를 가진 노드는 접근성 트리에 포커스 동작을 내보내고, 그 동작을 부르면 같은 노드에 `RequestFocus`를 보낸 것과 똑같이 포커스가 옮겨 가며 같은 `FocusGained`·`FocusLost` 이벤트가 같은 순서로 갑니다. 동작 비트가 없는 노드는 포커스 동작을 내보내지 않습니다()(시험 이름 fr71_focus_action_moves_focus_like_a_host_focus_request, fr71_focus_action_is_not_offered_unless_the_host_asked).
8. [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md) **컨테이너 역할(#838).** 컨테이너 역할(Menu, List, Group, TabList, Tree, Navigation)을 가진 노드는 자식을 하나로 합치지 않고 각 자식을 따로 접근 가능한 노드로 남기며(순회 그룹), 목록형(Menu, List, TabList, Tree)은 자식 수를 담은 컬렉션 정보를 낸다. 플랫폼 역할 매핑이 있는 창(macOS GraalVM, Windows, Linux)에서는 메뉴·목록·그룹 역할로 읽힌다 (fr71_a_container_role_keeps_its_children_as_separate_nodes). Kotlin/Native macOS 창도 같은 역할로 읽힌다(nfr8_declared_semantics_roles_reach_macos_ax_tree).
9. [leader, 2026-11-23] **모달은 뒤의 노드를 접근성 트리에서 뺍니다(#938).**
   - **무엇이 모달인가.** 열린 `Dialog`와 `Sheet`는 표현 방식과 상관없이 모달입니다. 다른 노드는 `Semantics` 수정자의 상태 비트 `modal`(비트 14, `1 << 14`)로 모달이 되고, 와이어에서 모달을 알아보는 길은 이 비트 하나입니다. 이 비트를 가진 `Popover`는 열려 있는 동안 모달이고, 그 밖의 노드는 트리에 있고 `hidden`이 아닌 동안 모달입니다. Host API는 `Modifier::modal(bool)`과 `SemanticsState::modal`입니다. 비트는 추가 전용이고 `SEMANTICS_STATE_MASK`가 넓어지므로 스키마 해시가 움직입니다. 모르는 비트가 `ProtocolError`라는 기준 4는 비트 15부터 적용됩니다.
   - **"뒤"의 뜻.** 모달이 하나라도 열려 있으면 가장 나중에 열린 모달 하나만 노출됩니다. 그 모달의 하위 트리에 있지 않은 모든 노드는 접근성 트리에서 빠집니다. 앱 바, 탐색, 페이지의 다른 노드, 그보다 먼저 열린 `Dialog`, `Sheet`, `Popover`가 모두 여기에 듭니다. 모달 안에서 연 `Popover`처럼 그 모달보다 나중에 열린 비모달 오버레이는 남습니다. 모달이 닫히거나 비트가 꺼지면 빠졌던 노드가 다시 들어오고, 겹친 모달이면 그 아래 모달이 다시 맨 위가 됩니다. 일시 메시지(21.4, 노드가 아님)와 Renderer가 그리는 창 단추(닫기, 최소화, 최대화)는 창의 것이라 이 규칙 밖이며 그대로 남습니다.
   - **플랫폼.** Renderer는 이 일을 공용 Compose 의미 트리에서 합니다(빠지는 노드와 그 하위 트리의 의미를 지우고 `hideFromAccessibility`로 둡니다). 그래서 그 트리를 읽는 모든 플랫폼의 접근성 트리에 똑같이 적용됩니다. macOS, Windows, Linux 창의 브리지, Android, iOS, 웹이 모두 그렇습니다. 플랫폼 고유의 모달 표시(`accessibilityModal`, UIA `IsModal`, AT-SPI `MODAL` 상태)는 포크의 창 코드이고 이 기준이 약속하지 않습니다.
   - **키보드.** 열린 `Dialog`와 `Sheet` 안에서 Tab과 Shift+Tab은 오버레이 안을 돌고 밖으로 나가지 않습니다(21.3.1의 포커스 규칙을 `Dialog`에도 같이 적용합니다). `modal` 비트를 가진 노드 안에서 Tab과 Shift+Tab은 그 노드 밖으로 나가지 않고, 끝에 닿으면 그 자리에 머뭅니다. Host의 포커스 요청(FR-65)은 막지 않습니다. 열릴 때 포커스가 오버레이 안으로 가고 닫히면 연 컨트롤로 돌아가는 것은 21.3.2의 규칙 그대로이며 이 기준이 새로 정하지 않습니다(`fr21_escape_returns_focus_to_the_opener`).
   - 수용 기준(자동):
     1. 열린 `Dialog` 뒤의 버튼은 의미 트리에 없고, 대화상자 안의 버튼은 있습니다. 닫으면 뒤의 버튼이 돌아옵니다(`fr71_modal_hides_background_from_accessibility_tree`).
     2. 열린 `Sheet` 위에 `Dialog`를 열면 시트의 내용과 페이지가 모두 빠지고 대화상자의 내용만 남습니다. 대화상자를 닫으면 시트의 내용이 돌아오고 페이지는 계속 빠져 있습니다(`fr71_stacked_modals_expose_only_the_topmost`).
     3. 페이지 안의 `Column`에 `modal` 비트를 주면 그 `Column`의 형제와 조상의 다른 자식이 빠지고 `Column` 안의 노드는 남습니다. 비트를 떼면 모두 돌아옵니다(`fr71_a_node_with_the_modal_bit_hides_everything_outside_it`).
     4. 열린 `Dialog` 안의 두 버튼 사이에서 Tab을 거듭 누르면 포커스가 대화상자 안을 돌아 첫 버튼으로 돌아오고, Shift+Tab도 대화상자 밖으로 나가지 않습니다(`fr71_dialog_tab_and_shift_tab_cycle_inside`). `Sheet`는 `fr21_centered_sheet_focus_trap_and_tab_cycle`이 같은 것을 확인합니다.
     5. `modal` 비트를 가진 노드 안에서 Tab과 Shift+Tab을 거듭 눌러도 포커스가 그 노드 밖으로 나가지 않습니다(`fr71_tab_does_not_leave_a_node_with_the_modal_bit`).
     6. `modal` 비트가 와이어로 왕복하고 비트 15가 `ProtocolError`가 됩니다(`fr71_modal_bit_round_trips`, `nfr7_unknown_semantics_bit_is_a_protocol_error`). `Modifier::modal(true)`가 상태 단어에 `1 << 14`를 보냅니다(`fr71_modal_modifier_sends_bit_14`).
   - 사람 손으로 확인하는 항목: `Dialog`를 연 채 VoiceOver(macOS, iOS), TalkBack, Narrator로 창을 훑어 대화상자 뒤의 노드가 읽히지 않고, 닫은 뒤 다시 읽히는지 확인합니다.
10. [leader, 2026-11-23] **콤보박스, 목록 상자, 선택지(#942).**
    - **어휘.** 역할 열거에 `ComboBox`(20), `ListBox`(21), `Option`(22)을 이어 붙입니다. 속성 219 `ActiveDescendant`(정수, 노드 id)는 `ComboBox` 노드에 두고, 그 콤보박스가 여는 `ListBox` 안의 `Option` 노드 가운데 지금 키보드가 가리키는 하나를 가리킵니다(WAI-ARIA `aria-activedescendant`). 속성이 없거나 0이면 가리키는 선택지가 없습니다. 없는 노드의 id는 오류가 아니고 가리키는 선택지가 없는 것으로 읽습니다. 선택지 목록을 다시 그리는 사이에 잠깐 생길 수 있는 일이기 때문입니다. 추가 전용이고 스키마 해시가 움직입니다.
    - **Host API.** `Modifier::role(Role::ComboBox)`, `Role::ListBox`, `Role::Option`, 그리고 `Modifier::active_descendant(&FocusHandle)`입니다. 선택지 위젯에 `focus_handle`로 묶은 손잡이를 넘기면 그 손잡이가 수정자를 만드는 때에 묶여 있는 노드의 id가 나갑니다. 아직 아무 노드에도 묶이지 않은 손잡이는 아무것도 보내지 않습니다. dioxus-compose처럼 노드 id를 직접 아는 쪽은 `active_descendant` 속성을 정수로 씁니다.
    - **Renderer, 모든 플랫폼 공통.** Compose의 `Role`에는 세 역할의 대응이 없으므로 1단계의 규칙대로 `stateDescription`에 역할 이름(`combobox`, `listbox`, `option`)을 싣습니다. `ListBox`는 기준 8의 컨테이너 역할입니다(순회 그룹, 자식 수를 담은 컬렉션 정보). Compose 의미 트리에는 `aria-activedescendant`에 해당하는 관계 속성이 없습니다. 그래서 Renderer는 가리키는 선택지의 이름(그 노드의 `AccessibleName`, 없으면 그 노드와 자손의 `Text`)을 콤보박스의 `stateDescription` 끝에 덧붙입니다. TalkBack에는 상태 설명으로, iOS VoiceOver에는 요소의 값으로 갑니다. 이 두 곳에는 관계 자체가 노출되지 않습니다.
    - **데스크톱 창 공통.** [leader 승인] (darkpyonix leader, 2026-12-26, #942) Renderer는 콤보박스가 가리키는 선택지를 접근성 요소의 id로 창에 넘깁니다. 편집할 수 있는 콤보박스도 같습니다. Windows, Linux, macOS 브리지는 이 id로 선택지를 찾고, 콤보박스의 값과 선택지의 이름을 비교하지 않습니다. 편집할 수 있는 콤보박스의 값은 입력한 글자라서 어느 선택지의 이름과도 같지 않을 수 있기 때문입니다. 창에 넘긴 요소 가운데 그 id의 선택지가 없으면 가리키는 선택지가 없습니다.
    - **macOS 창.** `ComboBox`는 `ElementRole.COMBO_BOX`(AXComboBox), `ListBox`는 `LIST`, `Option`은 `LIST_ITEM`으로 나갑니다(GraalVM 창과 Kotlin/Native 창의 역할 훅 모두). 창이 역할을 제 말로 하므로 GraalVM 창은 값에서 역할 이름을 빼고, 편집할 수 없는 콤보박스에서는 가리키는 선택지의 이름만 값으로 냅니다. 편집할 수 있는 콤보박스(`TextField`)의 값은 입력한 글자이므로, 값으로는 선택지의 이름이 나가지 않습니다. 두 창 모두 `ListBox`의 `AXSelectedChildren`으로 가리키는 선택지를, 콤보박스의 `AXLinkedUIElements`로 그 `ListBox`를 냅니다.
    - **Windows, Linux, 웹.** 포커스가 콤보박스에 있는 채로 가리키는 선택지가 바뀌면, Windows 창은 새 선택지에 UIA `SelectionItem_ElementSelected`를, Linux 창은 콤보박스에서 AT-SPI `active-descendant-changed`를 보냅니다. 웹은 `role="combobox"`와 `aria-activedescendant`를 냅니다.
    - **위젯.** 지금 이 역할과 속성을 스스로 쓰는 위젯은 없습니다. `Dropdown`은 Compose의 `Role.DropdownList`를 그대로 쓰고, 제안 목록을 가진 `TextField`는 없습니다. 이 기준은 어휘와 그 매핑을 정하고, 앱(예: Ember의 모델 선택기)과 dioxus-compose의 `role`, `aria-activedescendant`가 수정자와 속성으로 씁니다.
    - 수용 기준(자동):
      1. 세 역할이 20, 21, 22로 왕복하고 스키마가 역할 22개를 나열합니다(`fr71_combobox_listbox_option_roles_round_trip`, `fr71_every_new_role_round_trips_and_is_exposed`).
      2. `Modifier::active_descendant`가 묶인 손잡이 노드의 id를 `ActiveDescendant`로 보내고, 묶이지 않은 손잡이는 보내지 않습니다(`fr71_active_descendant_sends_the_option_node_id`).
      3. 세 역할의 노드가 역할 이름을 담은 상태 설명을 갖고, `ListBox`는 자식 수를 담은 컬렉션 정보를 냅니다(`fr71_combobox_listbox_and_option_reach_the_accessibility_node`). macOS 창의 역할 매핑은 `fr71_platform_role_every_role_compose_cannot_name_has_the_platforms_own`이 확인합니다.
      4. `ActiveDescendant`가 가리키는 선택지의 이름이 콤보박스의 상태 설명 끝에 붙고 편집할 수 없는 콤보박스에서는 GraalVM macOS 창의 값으로 나가며, 선택지가 바뀌면 따라 바뀌고, 없는 id는 아무것도 붙이지 않습니다(`fr71_active_descendant_names_the_active_option`).
      5. 입력한 글자가 어느 선택지의 이름과도 다른 편집할 수 있는 콤보박스에서도, 창에 넘긴 콤보박스 요소가 가리키는 선택지의 id를 담습니다. 선택지가 바뀌면 id도 바뀌고, 없는 노드를 가리키면 id가 없습니다(`fr71_an_editable_combobox_hands_the_window_the_active_option_id`).
    - 사람 손으로 확인하는 항목: 콤보박스에 포커스를 둔 채 화살표로 가리키는 선택지를 바꾸면 VoiceOver(macOS, iOS), TalkBack, Narrator가 새 선택지의 이름을 읽는지 확인합니다.
11. [leader 승인] (darkpyonix leader, 2026-11-27, #1092, #1093) **창이 플랫폼에 넘기는 요소의 네 규칙.** Ember 편집기 창의 macOS 실측(darkpyonix-ember#302)에서 나온 것으로, 데스크톱 창 세 곳(macOS, Windows, Linux)이 같은 요소 목록(`AppKitAccessibility.kt`의 `describe`)을 읽으므로 모두에 적용된다.
    - **선언한 역할이 먼저.** Host가 `Semantics`로 선언한 역할(플랫폼 역할이 있는 `TreeItem`, `TabList` 등과 `Tab`)은 눌리는 컨테이너가 Compose에서 얻는 `Button` 역할보다 앞선다. 눌리는 트리 행은 아웃라인 행(`AXRow`/`AXOutlineRow`), 눌리는 탭은 탭(`AXRadioButton`/`AXTabButton`)이고, 역할과 펼침 상태는 값 텍스트가 아니라 플랫폼의 속성으로 나간다(fr71_a_pressable_tree_row_is_a_row_of_the_outline_not_a_button, fr71_a_pressable_tab_is_a_tab_not_a_button).
    - **편집 칸은 내용으로 이름 붙지 않는다.** 편집 가능한 노드의 이름은 접근성 이름(내용 설명)뿐이고, 입력된 글은 값이다. 코드 편집기와 여러 줄 `TextField`는 여러 줄(`AccessibleState.MULTI_LINE`, macOS `AXTextArea`)이다(fr71_a_code_editor_is_a_text_area_not_named_by_its_document, fr71_a_multi_line_text_field_is_a_text_area_and_a_one_line_one_is_not).
    - **이름 있는 영역은 그룹.** 자기 이름 말고 아무 역할이 없는 노드가 남겨진 요소를 품으면 텍스트가 아니라 그룹이다. 품은 것이 없으면 텍스트 그대로다(fr71_a_named_region_holding_controls_is_a_group_not_text).
    - **같은 이름의 버튼은 하나.** 버튼 안의 버튼이 같은 이름이면 안쪽 것을 바깥 것에 합치고, 안쪽의 자식은 바깥 버튼의 자식이 된다. 이름이 다르면 따로 남는다(fr71_a_button_holding_a_button_of_the_same_name_is_one_button).

### FR-72 파일 열기와 저장 대화상자 (`Agreed`, 이슈 #483)

요청한 쪽: darkpyonix-ember#486(파일 선택기와 실제로 보낼 수 있는 전송 시트)와 #550(전송 시트). 앱이 플랫폼의 파일 열기·저장 대화상자를 띄울 수 없어서 파일 전송 화면이 파일을 고를 길이 없습니다. 이 항목은 앱이 대화상자를 요청하고 결과를 이벤트로 받는 길을 더합니다.

**FR-36과 같은 모양입니다.** Host가 명령 레코드로 요청하고, 플랫폼 API를 부르는 것은 Renderer이며, 결과는 `dispatch_event`의 이벤트로 돌아옵니다. 대화상자는 트리에 자리가 없고(요청이 끝나면 사라지므로 노드로 만들지 않습니다), Host가 `NSOpenPanel`이나 `IFileOpenDialog`를 직접 부르면 플랫폼마다 손으로 쓴 FFI가 생기고 결과가 Renderer를 거치지 않는 두 번째 입구가 됩니다(PR-1, PR-3). 모든 변경은 **추가 전용**이고 기존 태그는 바뀌지 않습니다.

#### 72.1 요청

명령 `ShowFileDialog` 하나가 다섯 가지 일을 합니다. `kind`는 닫힌 열거형입니다.

| `kind` | 값 | 고르는 것 | 결과의 경로 수 |
|---|---|---|---|
| `OpenFile` | 1 | 파일 하나 | 1 |
| `OpenFiles` | 2 | 파일 여럿 | 1 이상 |
| `OpenFolder` | 3 | 폴더 하나 | 1 |
| `OpenFolders` | 4 | 폴더 여럿 | 1 이상 |
| `Save` | 5 | 저장할 경로 하나 | 1 |

- **`request: u32`는 Host가 정합니다.** 결과 이벤트가 같은 값을 싣고 돌아옵니다. 아직 결과가 오지 않은 요청과 같은 값을 다시 보내면 그 명령은 버려지고 `ProtocolError`가 한 번 옵니다. 앞의 요청은 영향을 받지 않고, 결과도 그대로 하나 옵니다.
- **`window: u32`는 대화상자를 띄울 `Window` 노드의 id입니다(FR-53).** 0은 암묵적 루트 창(FR-20.8)입니다. 대화상자는 그 창에 대해 모달이고 다른 창은 계속 쓸 수 있습니다. 존재하지 않는 노드이거나 `Window`가 아니면 `UNKNOWN_NODE`로 보고하고, 요청마다 이벤트가 정확히 하나라는 규칙(72.2)에 따라 `Unavailable` 결과를 돌려줍니다.
- `title`(문자열): 대화상자 제목입니다. 비면 플랫폼 기본입니다. macOS의 시트는 제목을 보이지 않으므로 `message` 자리에 씁니다.
- `directory`(문자열): 처음 열 폴더입니다. 절대 경로여야 하고, 비었거나 없거나 읽을 수 없으면 플랫폼의 기본(마지막으로 쓴 폴더)입니다. 없는 폴더는 오류가 아닙니다.
- `name`(문자열): `Save`에서 칸에 미리 채울 파일 이름입니다. 경로 구분자는 허용하지 않고, 있으면 마지막 구분자 뒤만 씁니다. `Open*`에서는 무시합니다.
- **필터**: `filters`는 `(label, extensions)` 목록입니다. `extensions`는 점 없는 확장자를 쉼표로 이은 문자열입니다(`"png,jpg,jpeg"`). 비교는 대소문자를 가리지 않습니다. 목록이 비면 모든 파일을 고를 수 있습니다. 필터는 **고를 수 있는 파일을 제한**하며, 폴더 선택(`OpenFolder`, `OpenFolders`)에서는 무시합니다. `default_filter: u32`는 처음 선택된 필터의 위치이고 범위 밖이면 0입니다. 필터는 16개까지, 필터 하나의 확장자는 32개까지이며 넘으면 넘는 부분을 버립니다. 오류가 아닙니다. 확장자를 적었는데 정리하고 나면 하나도 남지 않는 필터(`"."`만 적은 경우)는 "모든 파일"이 되면 요청과 반대이므로 그 필터를 목록에서 뺍니다. `default_filter`는 빠진 필터를 센 원래 위치로 해석하고 같은 필터를 계속 가리킵니다.
- `Save`는 **덮어쓰기 확인을 항상 플랫폼 대화상자가 합니다.** 이미 있는 파일을 고르면 플랫폼이 묻고, 사용자가 허락한 경우에만 결과가 옵니다. Host가 끌 수 있는 값은 없습니다. 확인 문구와 동작은 플랫폼의 것이어야 사용자가 아는 대화상자와 같기 때문입니다. Renderer는 파일을 만들거나 덮어쓰지 않고 경로만 돌려줍니다.
- `Save`에서 사용자가 확장자 없는 이름을 입력하고 필터가 하나만 선택되어 있으면 플랫폼의 관례에 따라 그 필터의 첫 확장자를 붙일 수 있습니다. 어느 필터가 쓰였는지는 결과의 `filter`로 알립니다.

Host API는 `ctx.show_file_dialog(FileDialog::open_files().title("...").filter("이미지", &["png", "jpg"]).directory(dir), move |result| ...)`의 모양이고 `FileDialogResult`는 72.2의 값을 담습니다. 콜백은 UI 스레드에서 한 번만 불리고, 그 뒤 해제됩니다. 워커 스레드에서는 FR-36의 `NotificationSender`처럼 `Send`인 손잡이로 요청합니다(PR-3).

#### 72.2 결과

- 결과는 **새 이벤트 `FileDialogResult`** 하나입니다. `node_id = 0`, `handler_id = 0`이고, Host 자신에게 오는 사건이라 핸들러 조회를 거치지 않습니다(`NotificationActivated`와 같습니다). Host API는 요청 때 넘긴 콜백을 `request`로 찾아 부릅니다. 앱 전역 훅은 없습니다. 결과는 요청한 쪽의 것이기 때문입니다.
- 페이로드: `request: u32`, `status: u32`, `filter: u32`, `paths`(문자열).
- `status`는 닫힌 열거형입니다. `Chosen=1`, `Cancelled=2`, `Unavailable=3`. 모르는 값은 `ProtocolError`입니다.
  - `Chosen`: 사용자가 골랐습니다. `paths`에 경로가 하나 이상 있습니다.
  - `Cancelled`: 사용자가 닫거나 취소했습니다. 대화상자가 열려 있는 동안 그 창이 닫힌 경우도 같습니다. `paths`는 비어 있습니다.
  - `Unavailable`: 이 환경에서 대화상자를 띄울 수 없습니다(72.6). `paths`는 비어 있습니다. 오류가 아니므로 `ProtocolError`가 아니고, 프로세스는 죽지 않습니다.
- **요청마다 이벤트는 정확히 하나입니다.** 선택하든 취소하든 못 띄우든, 같은 `request`로 하나가 오고 둘은 오지 않습니다. 이 규칙이 있어야 Host가 대기 상태를 풀 수 있습니다. 예외는 프로세스가 끝나는 경우뿐이고, 그때는 받을 Host도 없습니다.
- **`paths`는 한 문자열입니다.** 경로가 여럿이면 `FilesDropped`(FR-27)와 같이 경로 사이를 NUL(U+0000) 한 바이트로 가르며, 이 바이트는 어느 데스크톱의 경로에도 들어갈 수 없습니다. 목록을 나르는 두 번째 방법을 만들지 않습니다.
- **Web에서는 `paths`의 각 항목이 경로가 아니라 72.9의 파일 참조입니다.** 브라우저는 경로를 주지 않기 때문입니다. 아래의 절대 경로 규칙은 네이티브의 것입니다. 앱은 어느 플랫폼에서든 고른 것을 `FileDialogResult::files()`(72.9)로 읽고 씁니다.
- **경로는 절대 경로이고 UTF-8입니다.** 상대 경로와 심볼릭 링크를 따라간 경로가 아니라 대화상자가 돌려준 그대로입니다. 고른 경로 중 하나라도 UTF-8로 나타낼 수 없으면(Linux에서만 가능하고, macOS에서 경로를 문자열로 읽지 못하는 경우도 같습니다) **결과 전체가 `Unavailable`**이고 나머지 경로도 보내지 않습니다. 고른 개수와 돌려준 개수가 다른 `Chosen`을 앱이 알아챌 길이 없고, 취소로 보내면 사용자가 고른 것이 있었는데 거짓이기 때문입니다. 파일을 떨어뜨리는 FR-27은 건너뛰고 나머지를 전달하지만, 대화상자에서 고른 것은 사용자가 이름을 짚어 고른 것이라 규칙이 다릅니다. 사용자는 나머지 파일도 받지 못하는 대신 앱이 무엇이 잘못되었는지 말할 수 있습니다. 앱은 이 `Unavailable`을 "선택한 파일 중 이름을 읽을 수 없는 것이 있습니다. 파일 이름을 확인한 뒤 다시 선택해 주세요"처럼 파일 이름을 확인하라는 안내로 보여 주는 것이 좋습니다(대화상자를 띄울 수 없는 환경과 같은 상태값이므로 문구는 앱이 상황에 맞게 정합니다).
- **긴 경로를 자르지 않습니다.** Windows의 `MAX_PATH`(260)를 넘는 경로도 `IShellItem`이 돌려주는 전체를 그대로 전달하고, 접두사(`\\?\`)는 붙이지 않습니다. 경로 한 개의 길이에 Renderer가 두는 상한은 없습니다. **한 번에 돌려주는 경로는 10000개까지입니다.** 사용자가 그보다 많이 골랐거나 이벤트의 문자열이 배치 버퍼가 감당하는 크기를 넘으면 `ProtocolError`가 아니라 **`Unavailable`**이고, 앞의 경로만 잘라 `Chosen`으로 보내지 않습니다. 사용자가 고른 것이 일부만 전달되면 앱이 그 사실을 모르기 때문입니다.
- `Chosen`인데 경로가 하나도 없으면 Renderer는 `Cancelled`를 보내고, Host는 경로 없는 `Chosen`을 받으면 `Unavailable`로 다룹니다. 앱이 빈 목록을 선택으로 처리하지 않게 하려는 것입니다.
- `filter`: 사용자가 마지막으로 선택한 필터의 위치입니다. 필터를 보내지 않았거나 `Chosen`이 아니면 `0xFFFF_FFFF`입니다.
- **같은 창에 요청이 겹치면 Renderer가 받은 순서대로 하나씩 띄웁니다.** 플랫폼의 모달 대화상자(macOS의 시트가 대표적입니다)는 창마다 하나뿐이기 때문입니다. 앞 요청이 끝나면 다음이 뜹니다. 다른 창의 요청은 서로 기다리지 않습니다. 이 순서는 Renderer 안의 상태이고 Host와 Renderer 사이의 큐가 아닙니다(PR-1).

#### 72.3 모달과 응답성

- **대화상자는 UI 스레드를 막지 않습니다.** 열려 있는 동안에도 이벤트 루프가 돌아 창이 다시 그려지고, 다른 창의 입력, 타이머, 애니메이션, 워커가 보낸 프레임 요청이 처리됩니다. 모달인 것은 **소유한 창의 입력**뿐입니다. 따라서 Renderer는 대화상자를 중첩된 이벤트 루프로 돌리는 방식이 아니라 플랫폼의 비동기 API(macOS의 `beginSheetModalForWindow:completionHandler:`)나 별도 스레드의 호출 뒤 UI 스레드로 돌려받는 방식으로 띄웁니다. 결과 이벤트는 UI 스레드에서 `dispatch_event`로 전달됩니다(PR-1).
- 대화상자가 열린 창의 입력(클릭, 키, 닫기 버튼)은 플랫폼 규칙대로 막힙니다. 창의 `WindowCloseRequested`(FR-53)는 대화상자가 닫힌 뒤에 처리됩니다. 앱 종료 요청은 이 규칙을 따르지 않고 FR-53의 종료 규칙을 따릅니다.
- 대화상자가 열려 있는 동안 소유한 창이 파괴되면(다른 경로로 `Window` 노드를 지움) 대화상자를 닫고 `Cancelled`를 하나 보냅니다.

#### 72.4 접근성과 키보드

- 대화상자는 플랫폼의 것이므로 키보드 조작(탭 이동, 화살표, Enter와 Esc, 주소 칸), 화면 낭독기, 큰 글자, 고대비, 입력기(IME)가 그 플랫폼의 대화상자와 같게 동작합니다. 이 저장소가 그 위에 덧그리거나 그 동작을 대신하는 Compose 위젯 대화상자를 만들지 않습니다. 직접 그린 대화상자는 위 항목들을 하나씩 다시 구현해야 하고 하나만 빠져도 사용자가 아는 대화상자와 달라지기 때문입니다.
- 대화상자가 닫히면 키보드 포커스는 열기 전에 포커스를 가졌던 노드로 돌아옵니다. 그 노드가 없어졌으면 창의 포커스 규칙(FR-65)을 따릅니다.
- Esc는 `Cancelled`입니다.

#### 72.5 와이어

경계 진입점은 하나도 늘지 않습니다(PR-2). 요청은 기존 배치의 레코드이고 결과는 기존 `dispatch_event`의 이벤트입니다. 태그 번호는 스키마의 태그 표를 가진 pW가 정했습니다. 명령 `ShowFileDialog`는 **26**(그때까지의 마지막 명령은 `RequestFocus`=25)이고, 이벤트 `FileDialogResult`는 **50**(마지막 이벤트 `ApplicationReopen`=47, 열린 변경이 48과 49를 씁니다)입니다. 정해진 것은 다음입니다.

- 명령 하나 `ShowFileDialog`: 머리, `request`, `window`, `kind: u16`, `default_filter: u16`, 문자열 넷(`title`, `directory`, `name`, `filters`)입니다. `filters`는 한 문자열이고 `label`과 `extensions` 쌍을 NUL로 이어 붙입니다(`"이미지\0png,jpg\0문서\0pdf,txt"`). 목록을 나르는 두 번째 방법을 만들지 않습니다.
- 이벤트 하나 `FileDialogResult`: 공통 머리 16바이트(`node_id = 0`, `handler_id = 0`) 뒤에 `request: u32`, `status: u32`, `filter: u32`, `paths: (offset, len)`입니다. 지금 `EventPayloadType`에 없는 모양이라 하나를 더합니다.
- `kind`와 `status`는 닫힌 열거형이고 스키마 해시에 들어갑니다. 모르는 값은 `ProtocolError`입니다.
- 이 항목이 더하는 것은 명령 하나, 이벤트 하나, 열거 둘뿐입니다. 기존 태그와 레코드는 바뀌지 않습니다(PR-4의 추가 전용).

#### 72.6 플랫폼

| 플랫폼 | 경로 | 비고 |
|---|---|---|
| macOS | `NSOpenPanel`, `NSSavePanel` | 소유한 창에 시트로 붙습니다 |
| Windows | `IFileOpenDialog`, `IFileSaveDialog`(COM) | 소유한 창의 `HWND`가 소유자입니다 |
| Linux | `xdg-desktop-portal`의 `org.freedesktop.portal.FileChooser` | 포털이 없으면 GTK 파일 선택기로 되돌아갑니다. 둘 다 없으면 `Unavailable` |
| iOS, Android | 이 항목의 범위 밖 | 요청하면 `Unavailable`. `UIDocumentPicker`와 Storage Access Framework는 이슈 #483에 이어 적습니다 |
| Web | File System Access API(`showOpenFilePicker`, `showSaveFilePicker`, `showDirectoryPicker`). 없으면 `<input type=file>`과 내려받기 | 72.9 |

- **구현은 단계로 나눕니다.** 1단계는 공통(스키마, codegen, Fake 시험, Kotlin 해석기)과 macOS, 2단계는 Windows, 3단계는 Linux 포털(X11 한정, GTK 폴백)입니다. 아직 구현되지 않은 플랫폼의 Renderer는 요청마다 즉시 `Unavailable`을 돌려줍니다. 지원하지 않는 플랫폼은 `Unavailable`이라는 규칙의 같은 경로입니다.
- **1단계가 들어간 지금의 상태(이슈 #483)**: macOS의 Kotlin/Native Renderer가 소유한 창에 시트를 띄웁니다(포크 `MacosFileDialogs`, `WINDOW_REVISION` e3088cc). Windows, Linux, iOS, Android, Web의 Renderer와 GraalVM 네이티브 이미지 Renderer는 모든 요청에 `Unavailable` 하나를 돌려줍니다. Windows는 2단계, Linux는 3단계에서 바뀌고, Web은 72.9가 들어오면 바뀝니다.
- 처음 이 표의 대상은 **데스크톱 셋**이었고, 모바일과 Web은 이슈 #483이 뺐습니다. **Web은 72.9로 더합니다**(소유자 지시 2026-11-13,). 모바일은 그대로 빠져 있습니다. 그 플랫폼에서도 Host 코드는 갈라지지 않습니다. 같은 요청이 `Unavailable`을 받습니다(FR-27, FR-36의 `Unsupported`와 같은 규칙).
- **플랫폼 대화상자 코드는 Compose 포크(`thisisthepy/compose-multiplatform-core-extended`)에 있고, 이 저장소는 Renderer가 그 호출을 부르는 접착과 명령·이벤트 해석만 가집니다**(19.8, INTENT D19). 포크가 하는 일은 창 핸들을 받아 대화상자를 띄우고 결과를 콜백으로 돌려주는 것까지입니다.
- Linux의 포털은 샌드박스(Flatpak, Snap)에서 앱이 접근할 수 있는 경로를 돌려줍니다. 포털이 문서 포털의 경로(`/run/user/<uid>/doc/...`)를 돌려주면 그것이 `paths`에 그대로 담깁니다.

#### 72.7 수용 기준

1. 명령 `ShowFileDialog`와 이벤트 `FileDialogResult`가 PR-4 프로토콜 벡터에 들어가 Rust와 Kotlin 양쪽에서 같은 바이트로 왕복합니다. 모르는 `kind`와 `status`가 `ProtocolError`가 되고 프로세스가 죽지 않습니다(시험 이름 `fr72_file_dialog_records_round_trip_and_unknown_enums_are_errors`).
2. 경계 진입점 목록(PR-2)이 이 변경 전과 같습니다(시험 이름 `pr2_boundary_surface_unchanged_by_file_dialog`).
3. 선택하든 취소하든 못 띄우든, 같은 `request`를 실은 `FileDialogResult`가 **정확히 하나** 옵니다. Fake Renderer로 세 경우를 확인합니다(시험 이름 `fr72_every_request_gets_exactly_one_result`).
4. 이미 결과를 기다리는 `request`를 다시 보내면 `ProtocolError`가 한 번 오고 앞 요청의 결과는 하나만 옵니다(시험 이름 `fr72_duplicate_pending_request_is_a_protocol_error`).
5. 같은 창에 요청 둘을 보내면 두 번째가 첫째의 결과 뒤에 뜨고, 결과도 그 순서로 옵니다. 다른 창의 요청은 기다리지 않습니다(시험 이름 `fr72_requests_on_one_window_are_shown_in_order`).
6. 존재하지 않는 `window`는 `UNKNOWN_NODE` 보고와 함께 `Unavailable` 결과 하나를 만듭니다(시험 이름 `fr72_unknown_window_reports_and_answers_unavailable`).
7. 경로가 NUL로 가른 한 문자열로 오고, 한글 경로와 260자를 넘는 경로가 잘리지 않고 UTF-8로 도착합니다. UTF-8로 나타낼 수 없는 경로가 하나라도 있으면 결과 전체가 `Unavailable`입니다(시험 이름 `fr72_paths_arrive_whole_utf8_and_a_non_utf8_path_answers_unavailable`).
8. 10001개 경로를 고르면 `Unavailable`이고 `Chosen`이 일부만 가지 않습니다(시험 이름 `fr72_more_than_ten_thousand_paths_answers_unavailable`). 필터가 16개, 확장자가 32개를 넘으면 넘는 부분만 버려지고 요청은 처리됩니다(시험 이름 `fr72_filters_over_the_limit_are_trimmed_not_rejected`).
9. 대화상자가 열려 있는 동안 UI 스레드의 이벤트 루프가 돌아, 같은 창 밖의 애니메이션과 다른 창의 입력이 처리됩니다. 대화상자를 연 채 워커가 보낸 프레임 요청이 100ms 안에 렌더됩니다(시험 이름 `fr72_ui_loop_keeps_running_while_a_dialog_is_open`, 데스크톱 렌더러 시험).
10. 소유한 창을 지우면 열려 있던 대화상자가 닫히고 `Cancelled`가 하나 옵니다(시험 이름 `fr72_closing_the_owner_window_cancels_the_dialog`).
11. iOS, Android 렌더러(와 포털도 GTK도 없는 Linux)에서 요청이 `Unavailable` 하나를 돌려주고 `ProtocolError`가 없습니다(시험 이름 `fr72_unsupported_platform_answers_unavailable`).
12. **수동 확인, macOS·Windows·Linux(포털과 GTK 폴백 각각)의 배포 빌드에서 기록합니다.**
    - `OpenFile`, `OpenFiles`, `OpenFolder`, `OpenFolders`, `Save`가 플랫폼 대화상자로 뜨고 `title`, `directory`, `name`이 반영됩니다.
    - 필터가 고를 수 있는 파일을 제한하고 `default_filter`가 처음 선택된 필터입니다.
    - 존재하는 파일을 `Save`로 고르면 플랫폼이 덮어쓰기를 묻고, 거절하면 대화상자가 그대로 열려 있으며 이벤트가 오지 않습니다.
    - macOS에서 시트로 창에 붙고, 시트가 열려 있는 동안 그 창만 입력이 막힙니다.
    - 키보드만으로 열기부터 선택·취소까지 할 수 있고, 화면 낭독기가 대화상자를 읽습니다.
    - 취소하고 선택한 뒤 포커스가 열기 전의 노드로 돌아옵니다.
    - 공백, 한글, 이모지, 260자를 넘는 경로가 그대로 도착합니다.

72.9(Web과 `PickedFile`)의 기준():

13. `FileHandles`, `FileCall`, `ReleaseFileHandle`이 PR-4 프로토콜 벡터에서 Rust와 Kotlin이 같은 바이트로 왕복하고, 모르는 `delivery`, `op`, `kinds` 글자가 `ProtocolError`입니다(시험 이름 `fr72_web_file_records_round_trip`). 경계 진입점이 그대로입니다(시험 이름 `pr2_boundary_surface_unchanged_by_web_files`).
14. Fake Renderer로, Web의 요청마다 `FileHandles` 또는 `FileDialogResult` 중 하나가 정확히 하나 옵니다(시험 이름 `fr72_web_every_request_gets_exactly_one_answer`).
15. `Chosen { paths, filter }`로 쓴 코드가 그대로 컴파일되고, 네이티브에서 `files()`가 `paths`와 같은 순서, 같은 수이며, `PickedFile::read`와 `write`가 그 경로의 파일을 워커에서 읽고 원자적으로 씁니다(시험 이름 `fr72_native_picked_files_read_and_write_their_paths`).
16. Web에서 `FileHandles`가 만든 `Chosen`의 `paths`가 `webfile:<핸들>/<이름>` 참조이고, `files()`의 `name()`과 `delivery()`가 이벤트의 값과 같습니다. 한 핸들의 마지막 `PickedFile`이 버려지면 `ReleaseFileHandle`이 한 번 갑니다(시험 이름 `fr72_web_files_come_from_references_and_release_their_handles`).
17. Web, File System Access가 있을 때: 연 파일에 쓰고 다시 쓰면 같은 파일이 바뀌고 `delivery`가 `Handle`입니다. Playwright의 Chromium에서 고르기 창을 시험 핸들로 바꿔 CI로 돌립니다(시험 이름 `fr72_web_a_resave_writes_the_same_file`).
18. Web, 그 API가 없을 때(시험에서 `showOpenFilePicker`, `showSaveFilePicker`, `showDirectoryPicker`를 지운 페이지): 열기가 `Upload`이고 `write`가 `ReadOnly`이며, 저장이 `Download`이고 `write`가 내려받기 하나를 만들고 `can_write_again()`이 false입니다(시험 이름 `fr72_web_fallback_reports_upload_and_download`).
19. Web: `<input>`을 닫으면 `Cancelled`, `AbortError`는 `Cancelled`, 활성화 없는 요청의 `SecurityError`는 `Unavailable`입니다(시험 이름 `fr72_web_cancel_and_refusal_map_to_their_status`).
20. Web: 놓은 핸들(`ReleaseFileHandle` 뒤)이나 모르는 핸들에 대한 연산이 `NotFound`이고 `ProtocolError`가 아닙니다(시험 이름 `fr72_web_an_unknown_handle_is_not_found`).
21. Web: 4 KiB를 넘는 이름 목록(파일 500개)이 `Chosen`으로 모두 도착하고(시험 이름 `fr72_web_a_long_name_list_arrives_whole`), 1 MiB 파일이 `read`로 읽힙니다(시험 이름 `fr72_web_reads_a_file_larger_than_the_event_buffer`). **이 기준은 이슈 #583이 들어와야 통과할 수 있고, 그 전에는 72.9가 `Done`이 되지 않습니다.** #583 전에는 같은 요청이 `Unavailable`, 같은 읽기가 `TooLarge` 하나를 받는 것을 확인합니다(시험 이름 `fr72_web_an_answer_over_the_event_buffer_fails_whole`).
22. 수동, Chrome, Firefox, Safari 각각에서 notepad로 열기, 고치기, 저장, 다시 저장을 하고, Chrome은 같은 파일이 바뀌는 것, 나머지는 내려받기가 되고 앱이 그렇다고 알리는 것을 기록합니다.

#### 72.8 열린 질문

1. **필터에 플랫폼 형식(UTI, MIME)을 더할지.** 확장자만으로는 확장자 없는 형식(macOS의 번들, Linux의 MIME)을 못 거릅니다. 첫 단계는 확장자와 레이블만 받습니다. 요청하는 앱(Ember)이 확장자로 충분한지 확인이 필요합니다.
2. **폴더 선택에서 폴더 만들기 단추.** 플랫폼 기본이 다릅니다(macOS는 켜짐, Windows는 항상). 지금은 플랫폼 기본을 그대로 씁니다.
3. **마지막으로 쓴 폴더의 기억.** `directory`가 비었을 때 플랫폼이 기억하는 폴더를 쓰는데, 플랫폼마다 앱 단위인지 대화상자 단위인지 다릅니다. 앱이 기억을 정하고 싶다면 `directory`를 직접 넘깁니다.
4. **모바일.** `UIDocumentPicker`와 Storage Access Framework는 반환값이 경로가 아니라 접근 권한을 가진 핸들(URI)입니다. Web의 같은 문제는 72.9의 `PickedFile`과 파일 참조로 답했습니다(2026-11-13). 모바일의 URI도 같은 자리에 들어갈 수 있지만, 그 구현은 아직 정하지 않았습니다.

#### 72.9 Web과 `PickedFile` (, 이슈 #529, #483)

소유자 지시(2026-11-13): 브라우저에서 사용자의 로컬 파일에 접근하는 API도 쓸 수 있게 합니다. 새 Web 전용 API가 아니라 이 항목의 대화상자를 Web에서 구현합니다. **앱은 모든 플랫폼에서 같은 API를 씁니다.** 고르는 것은 `ctx.show_file_dialog(...)` 그대로이고, 고른 것을 읽고 쓰는 것은 결과의 `files()`가 주는 `PickedFile`입니다.

```rust
pub enum FileDialogResult {
    Chosen { paths: Vec<String>, filter: Option<usize> },   // 그대로입니다
    Cancelled,
    Unavailable,
}

impl FileDialogResult {
    /// 고른 것을 읽고 쓸 수 있는 손잡이로 줍니다. `paths`와 같은 순서, 같은 수이고,
    /// `Chosen`이 아니면 비어 있습니다.
    pub fn files(&self) -> Vec<PickedFile>;
}

#[derive(Clone)]
pub struct PickedFile { /* 네이티브: 경로, Web: Renderer가 가진 핸들 번호 */ }

pub enum Delivery {
    /// 파일 시스템의 그 파일입니다. 다시 쓰면 같은 파일이 바뀝니다.
    Handle,
    /// 브라우저가 내용을 건네준 사본입니다(`<input type=file>`). 읽기만 됩니다.
    Upload,
    /// 저장이 내려받기가 되었습니다. 쓸 때마다 새 내려받기이고, 같은 파일을 다시 바꿀 수 없습니다.
    Download,
}

impl PickedFile {
    pub const MAX_READ_BYTES: u64 = 256 * 1024 * 1024;

    #[cfg(not(target_arch = "wasm32"))]
    pub fn from_path(path: impl Into<String>) -> PickedFile;   // 네이티브만
    pub fn name(&self) -> &str;                 // 파일 이름(경로 아님)
    pub fn path(&self) -> Option<&str>;         // 네이티브만 Some
    pub fn is_folder(&self) -> bool;
    pub fn delivery(&self) -> Delivery;         // 네이티브는 언제나 Handle
    pub fn can_write_again(&self) -> bool;      // Handle이고 폴더가 아니면 true
    pub async fn read(&self) -> Result<Vec<u8>, FileError>;
    pub async fn write(&self, bytes: impl Into<Vec<u8>>) -> Result<(), FileError>;
    pub async fn entries(&self) -> Result<Vec<PickedFile>, FileError>;   // 폴더의 바로 아래
    pub async fn child(&self, name: &str, create: bool) -> Result<PickedFile, FileError>;
}

#[non_exhaustive]
pub enum FileError { NotFound, PermissionDenied, ReadOnly, NotAFolder, IsAFolder,
                     TooLarge { len: u64, limit: u64 }, Unavailable(String), Io(String) }
```

- **`Chosen { paths, filter }`는 바뀌지 않습니다.** 칸을 더하면 그 모양으로 쓴 코드가 컴파일되지 않습니다. 열거형 변형의 칸은 모두 공개라서 숨긴 칸도 같습니다. 그래서 고른 것을 읽고 쓰는 길은 메서드 `files()`로 둡니다.
- **Web의 `paths`는 파일 참조입니다.** 항목마다 `webfile:<핸들 번호>/<이름>` 꼴의 문자열이고, `files()`가 그것을 `PickedFile`로 바꿉니다. 핸들을 나를 칸이 `paths`밖에 없기 때문입니다. 경로가 아니므로 앱은 이 문자열을 풀어 쓰지 않고 `files()`, `name()`을 씁니다. 브라우저의 파일 이름에는 `/`가 들어갈 수 없으므로 이 꼴은 모호하지 않습니다. 네이티브의 `paths`는 지금과 같은 절대 경로이고, `files()`는 그 경로들의 `PickedFile`입니다.
- `PickedFile`은 `Clone`입니다. Web에서 한 핸들로 만든 마지막 `PickedFile`이 버려지면 Host가 명령 `ReleaseFileHandle { handle: u32 }`(명령 태그 34)로 Renderer의 핸들을 놓습니다. 아직 `PickedFile`로 바꾸지 않은 참조의 핸들은 페이지가 닫힐 때까지 남습니다. 놓인 핸들의 참조로 다시 `files()`를 부르면 그 `PickedFile`의 연산은 `NotFound`입니다.
- `read`는 파일 전체를 한 번에 읽고, 크기가 `MAX_READ_BYTES`(256 MiB)를 넘으면 읽기 전에 `TooLarge`입니다. 나눠 읽는 길은 두지 않습니다.
- **네이티브의 `PickedFile`은 경로입니다.** `read`, `write`, `entries`, `child`는 Host 워커에서 `std::fs`로 하고(PR-3), 쓰기는 FR-79와 같이 임시 파일과 `rename`으로 원자적입니다. 대화상자가 돌려준 경로를 그대로 쓰므로 72.2의 규칙(절대 경로, UTF-8)이 그대로입니다. 대화상자 없이 경로로 `PickedFile`을 만드는 길(`PickedFile::from_path`)은 네이티브에만 있고, notepad가 되살린 세션의 경로에 씁니다(FR-79.7).
- **Web의 핸들은 다시 불러온 페이지에서 쓸 수 없습니다.** `FileSystemFileHandle`은 IndexedDB에 담을 수 있지만, 담지 않습니다. 쓸 때 브라우저가 권한을 다시 묻고, "최근 파일"은 이 항목이 약속하는 것이 아니기 때문입니다. 새로 고침 뒤의 저장은 "다른 이름으로 저장"입니다.

**Web: File System Access API가 있을 때(Chromium 계열).**

| `kind` | 부르는 것 | `Delivery` |
|---|---|---|
| `OpenFile`, `OpenFiles` | `showOpenFilePicker({ multiple })` | `Handle` |
| `OpenFolder` | `showDirectoryPicker({ mode: "readwrite" })` | `Handle`(폴더) |
| `OpenFolders` | `showDirectoryPicker` 한 번, 결과 하나 | `Handle`(폴더) |
| `Save` | `showSaveFilePicker({ suggestedName: name, types })` | `Handle` |

- `OpenFolders`는 Web에서 폴더 하나만 고릅니다. 브라우저에 폴더 여럿을 고르는 길이 없기 때문입니다. `Chosen`의 경로 수 "1 이상"(72.1)에 맞습니다.
- `filters`는 `types`의 `{ description: label, accept: { <형식>: [".png", ...] } }`가 됩니다. `default_filter`는 그 필터를 목록 맨 앞에 둡니다. 브라우저에 "처음 고른 필터" 칸이 없기 때문입니다. `title`과 `directory`는 쓰지 않습니다. 브라우저에 제목 칸이 없고, 절대 경로로 시작 폴더를 줄 수 없기 때문입니다. 대신 `id`에 앱 식별자(FR-79.2)를 줘 브라우저가 이 앱의 마지막 폴더를 기억하게 합니다. 식별자가 없으면 `id`를 주지 않습니다.
- 덮어쓰기 확인은 `showSaveFilePicker`가 합니다(72.1의 "플랫폼 대화상자가 확인" 그대로).
- **다시 저장**: `Handle`인 파일의 `write`는 `createWritable()`, `write`, `close()`이고, 브라우저가 임시 파일에 쓴 뒤 `close`에서 바꾸므로 원자적입니다. 쓰는 바이트는 배치를 적용하는 호출 안에서 공유 메모리의 뷰를 `slice()`해 브라우저의 버퍼로 한 번 복사합니다. 스트림의 `write`는 나중에 처리되고 그 사이 `memory.grow`가 뷰를 무효로 만들 수 있으므로, 이 복사 한 번은 줄일 수 없습니다. Rust와 Kotlin 사이의 복사는 없습니다(PR-6).
- **쓰기 권한**: `showOpenFilePicker`로 연 파일에 처음 쓸 때 Renderer는 `requestPermission({ mode: "readwrite" })`를 부르고, 브라우저가 한 번 묻습니다. 거절하면 `PermissionDenied`입니다. `showSaveFilePicker`의 핸들은 이미 쓰기 권한이 있습니다.
- **사용자 활성화**: 브라우저는 사용자의 클릭이나 키 직후에만 고르기 창을 엽니다. 클릭 핸들러에서 요청하면 그 `dispatch_event`의 배치를 같은 호출 스택에서 적용하므로(PR-1, PR-2) 활성화 안에서 열립니다. 타이머나 워커 결과에서 요청해 브라우저가 거절하면(`SecurityError`, `NotAllowedError`) 결과는 `Unavailable`입니다. 사용자가 닫으면(`AbortError`) `Cancelled`입니다.

**Web: 그 API가 없을 때(Firefox, Safari).**

- `OpenFile`, `OpenFiles`: 화면 밖의 `<input type=file accept=".png,.jpg" [multiple]>`을 누릅니다. 결과는 `Upload`이고, `read`는 되며 `write`와 `child`는 `ReadOnly`입니다. 닫으면 `<input>`의 `cancel` 이벤트로 `Cancelled`가 됩니다(요청마다 답 하나).
- `OpenFolder`, `OpenFolders`: `<input type=file webkitdirectory>`입니다. 결과는 `Upload` 폴더 하나이고, `entries`는 브라우저가 준 파일들을 `webkitRelativePath`로 다시 세운 나무입니다. 읽기만 됩니다.
- `Save`: 고르기 창이 없습니다. 결과는 바로 `Chosen`이고 `Delivery::Download`, `name()`은 요청의 `name`입니다. `write`를 부를 때마다 그 이름으로 내려받기가 하나 일어납니다(`Blob`과 `<a download>`). 브라우저가 이름을 바꿀 수 있고(`name (1).txt`), 덮어쓰기 확인은 없으며, `can_write_again()`은 false입니다. 앱은 다음 저장을 "다른 이름으로 저장"으로 다룹니다. 이 브라우저들에서는 저장할 때마다 내려받기가 하나 생깁니다. 저장을 `Unavailable`로 두는 것보다 낫다고 판단했습니다(2026-11-13).
- 결과가 어느 길이었는지는 언제나 `delivery()`로 압니다. 앱은 브라우저 이름을 보고 갈라지지 않습니다.

**와이어(새 진입점 없음, PR-2 그대로).**

- 대화상자 요청은 기존 `ShowFileDialog`(26)입니다. 바뀌지 않습니다.
- Web의 `Chosen`은 새 이벤트 `FileHandles`(이벤트 태그 58)로 옵니다. 공통 머리 16바이트(`node_id = 0`, `handler_id = 0`) 뒤에 `request: u32`, `status: u32`, `filter: u32`, `delivery: u32`(`Handle=1`, `Upload=2`, `Download=3`), `first_handle: u32`, 문자열 `names`(NUL로 이음), 문자열 `kinds`(파일은 `f`, 폴더는 `d`를 이름마다 한 글자)입니다. 핸들 번호는 Renderer가 정하고 `first_handle`부터 차례입니다. Host는 이것을 72.2의 `Chosen`으로 바꿔 `paths`에 파일 참조를 담습니다. `Cancelled`와 `Unavailable`은 기존 `FileDialogResult`(50)로 옵니다. **요청마다 둘 중 하나가 정확히 하나** 옵니다(72.2의 규칙). `entries`와 `child`의 답도 `FileHandles`입니다.
- 파일 연산은 새 명령 `FileCall`(명령 태그 33)입니다. 머리, `request: u32`, `op: u16`(`Read=1`, `Write=2`, `Entries=3`, `Child=4`), `create: u16`, `handle: u32`, 문자열 `name`(`Child`에서만), 바이트 `data`(`Write`에서만)입니다. `Read`와 `Write`의 답은 FR-79의 `IoAnswer`(57)입니다.
- `delivery`, `op`, `kinds`의 글자는 닫힌 열거형이고, 모르는 값은 `ProtocolError`입니다.
- 모르는 핸들은 `ProtocolError`가 아니라 `IoAnswer`의 `NotFound`입니다. 핸들은 페이지가 다시 불리면 사라지는데, 그것은 앱의 잘못이 아니기 때문입니다.
- **4 KiB를 넘는 `FileHandles`와 `IoAnswer`는 이슈 #583에 달려 있습니다.** Web의 이벤트 버퍼는 지금 4096바이트로 고정이고, 그보다 큰 이벤트를 나르는 규칙은 #583이 정합니다. #583이 들어오기 전에는 이름 목록이 버퍼에 들어가지 않는 `FileHandles`는 `Unavailable`인 `FileDialogResult` 하나가 되고(72.2의 "일부만 보내지 않음"), 버퍼를 넘는 읽기는 값 대신 그 파일의 길이를 4바이트 little-endian으로 실은 `TooLarge` 답 하나가 됩니다. FR-79.5와 같은 `IoAnswer`이고 같은 규칙입니다. 그래서 Web의 긴 경로 목록과 큰 읽기는 #583이 들어와야 `Done`입니다(72.7 기준 21).
- 이 절이 더하는 것은 명령 둘(33, 34), 이벤트 하나(58), 열거 둘입니다. 기존 태그와 레코드는 바뀌지 않습니다.


### FR-73 프로그램에서 클립보드에 글자 쓰기 (`Draft`, 이슈 #471)

요청한 쪽: darkpyonix-ember(FR-T14, 채널 오너 화면의 초대 링크 '복사' 버튼). 지금 복사는 사용자가 끌어서 고른 글자를 Renderer가 클립보드에 직접 넣는 것(FR-33, FR-47)뿐이어서, 앱 코드가 "이 글자를 복사해 줘"라고 말할 길이 없습니다. 이 항목은 그 길을 더합니다. 읽기(붙여넣기를 프로그램이 읽는 것)는 범위 밖입니다.

**FR-36, FR-72와 같은 모양입니다.** Host가 명령 레코드 하나로 요청하고, 플랫폼 클립보드를 부르는 것은 Renderer입니다. 경계에 함수가 늘지 않고(PR-2) 스키마의 명령 하나가 늘며, 스키마 해시가 움직입니다(추가 전용).

- **명령 `SetClipboardText`(명령 태그 29)**: 페이로드는 문자열 참조 하나(`text`)이며, 다른 명령(`ShowMessage` 등)과 같은 문자열 영역 참조 규약을 씁니다(PR-4). 26은 FR-72의 `ShowFileDialog`, 27은 FR-74의 `SetOverlayTokens`, 28은 FR-38 기준 17의 `EditCodeGroup`입니다(태그와 문자열 규약 정정).
- **Renderer**: Compose의 플랫폼 클립보드(Compose 기본 클립보드 API)에 `text`를 일반 글자로 넣습니다. 새 플랫폼 코드는 없습니다. 빈 문자열은 클립보드를 빈 글자로 바꿉니다.
- **이벤트는 없습니다.** 요청 하나에 결과 이벤트를 만들지 않습니다. 클립보드를 쓸 수 없는 환경(헤드리스 등)에서는 조용히 아무 일도 하지 않으며 `ProtocolError`가 아닙니다. 쓰기가 성공했는지 알아야 하는 앱은 지금 없습니다. 필요해지면 FR-72처럼 요청 번호와 결과 이벤트를 더하는 일이 추가 전용으로 가능합니다.
- **Host API**: `compose_rust::clipboard::set_text(&str)`. 이벤트 핸들러나 효과 안에서 부릅니다(다른 Host 호출과 같은 규칙입니다. 작업자 스레드에서 직접 부르지 않고, 신호를 통해 UI 쪽에서 부릅니다, PR-3). 호출한 프레임의 배치에 명령으로 실려 나갑니다.
- **크기**: `text`는 64 KiB까지입니다. 넘으면 호출은 아무것도 보내지 않고 `Err`를 돌려줍니다. 초대 링크나 코드 조각이 쓰는 크기이며, 큰 데이터를 클립보드에 싣는 용도가 아닙니다.
- **민감한 글자**: 클립보드는 다른 앱과 클립보드 기록 도구가 읽을 수 있습니다. 비밀번호, 토큰, 개인 키처럼 남에게 보이면 안 되는 값을 이 호출로 복사하지 않습니다. Renderer는 `text`를 로그에 남기지 않습니다(길이만 남길 수 있습니다). 비밀번호 칸의 값을 복사하게 만드는 길은 이 항목에 없습니다.

수용 기준.
1. `set_text("초대 링크")`가 명령 레코드 하나(태그 29)로 인코딩되고 Rust와 Kotlin이 같은 바이트로 왕복합니다(프로토콜 벡터)(시험 이름 fr73_set_clipboard_text_round_trips).
2. Renderer가 명령을 받으면 플랫폼 클립보드 대역(가짜 클립보드)에 그 글자가 들어갑니다. 한글과 줄바꿈과 이모지가 그대로입니다(시험 이름 fr73_renderer_writes_the_text_to_the_clipboard).
3. 빈 문자열은 클립보드를 빈 글자로 바꿉니다(시험 이름 fr73_empty_text_clears_the_clipboard).
4. 64 KiB를 넘는 글자는 `Err`이고 배치에 아무것도 실리지 않습니다(시험 이름 fr73_oversized_text_is_refused_by_the_host).
5. 클립보드를 쓸 수 없는 환경에서 명령은 아무 일도 하지 않고 프로세스는 계속 돕니다(시험 이름 fr73_unavailable_clipboard_is_silently_ignored).
6. Renderer의 어느 로그 줄에도 `text`의 내용이 들어가지 않습니다(시험 이름 fr73_clipboard_text_is_never_logged).

### FR-74 오버레이 테마 토큰과 기하 구조 제어 (`Draft`, 이슈 #506)

요청한 쪽: darkpyonix-ember(#739, #740, `docs/DESIGN.md` §2, §4.6). Ember는 모든 OS에서 24px 연속 곡률 모서리(`corner-xl`), 지정된 팝업과 시트 그림자, 여백, 반투명 배경(scrim)을 쓰는 단일 디자인을 필요로 합니다. `Theme::with_palette`는 색상 역할만 재정의하므로 툴킷의 `Dialog`, `Menu`, `Dropdown`, `Sheet`에 대한 모양(shape), 여백(padding), 그림자/고도(elevation), 스크림(scrim)을 앱 단위로 일괄 지정할 수 없습니다. 이 항목은 애플리케이션 레벨의 오버레이 테마 토큰과 개별 노드 속성을 제공하여 기본 동작을 해치지 않고 디자인을 맞출 수 있게 합니다.

- **명령 `SetOverlayTokens`(명령 태그 27)**: 오버레이 기하 구조와 효과를 지정하는 고정 길이 레코드입니다.
  - `sheet_corner_radius: u16`: 시트 모서리 반지름(dp, 0은 시스템 기본).
  - `dialog_corner_radius: u16`: 대화상자 모서리 반지름(dp, 0은 시스템 기본).
  - `popup_corner_radius: u16`: 메뉴/드롭다운 모서리 반지름(dp, 0은 시스템 기본).
  - `sheet_elevation: u16`: 시트 고도(dp, 0은 시스템 기본).
  - `popup_elevation: u16`: 팝업 고도(dp, 0은 시스템 기본).
  - `dialog_elevation: u16`: 대화상자 고도(dp, 0은 시스템 기본).
  - `sheet_padding: u16`: 시트 내용 여백(dp, 0은 시스템 기본).
  - `dialog_padding: u16`: 대화상자 내용 여백(dp, 0은 시스템 기본).
  - `scrim: u32`: ARGB 스크림 색상(0은 시스템 기본).
- **노드 레벨 우선순위**:
  - `Sheet`는 노드가 자체 모양(`node.containerShape`), 자체 여백(`node.setsOwnPadding()`), 자체 배경(`node.setsOwnBackground()`), 자체 고도(`node.setsOwnElevation()`)를 지정하면 시스템 기본이나 테마 토큰보다 노드의 값을 우선 적용합니다.
  - `PropertyKind::Scrim(128)`: 개별 `Sheet`, `Dialog`, `Menu` 노드에 지정 가능한 스크림 `Paint` 속성입니다.
- **Host API**:
  - `OverlayTokens`: 빌더 패턴으로 각 필드를 설정하는 `Copy` 구조체입니다.
  - `Theme::with_overlay_tokens(self, &'static OverlayTokens) -> Self`.
  - `Sheet`, `Dialog`, `Menu` 빌더에 `.scrim(paint)` 지원.

수용 기준:
1. `Theme::with_overlay_tokens`가 설정되면 `SetOverlayTokens`(명령 태그 27)가 인코딩되어 렌더러로 전달됩니다(시험 이름 fr74_overlay_tokens_command_round_trips).
2. `Sheet`가 테마의 `sheet_corner_radius`와 `scrim`을 반영하여 렌더링되고, 노드에 직접 지정한 모서리 반지름과 스크림이 테마 토큰보다 우선합니다(시험 이름 fr74_sheet_honors_overlay_tokens_and_own_modifiers).
3. `Dialog`와 `Menu`가 테마의 스크림과 모서리 설정을 반영하고, 개별 노드의 `scrim` 속성을 존중합니다(시험 이름 fr74_dialog_and_menu_honor_scrim_and_tokens).

**일시 메시지의 그림자**(이슈 #446). 일시 메시지는 노드가 아니므로(21.4) 수정자를 받지 않습니다. 대신 오버레이 토큰에 `toast_elevation`(dp)과 `toast_corner_radius`(dp)를 더합니다. 0이면 디자인 시스템의 값입니다. 앱은 `SetOverlayTokens`로 한 번 정합니다. 레코드 길이가 늘어 스키마 해시가 움직입니다. 수용 기준: `toast_elevation(8)`을 준 뒤 띄운 메시지 아래에 그림자가 그려지고(픽셀), 0이면 디자인 시스템의 모양입니다(fr74_toast_elevation_token).

**일시 메시지의 색, 테두리, 여백, 글자**(이슈 #781, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 일시 메시지의 채움색과 글자색, 테두리 두께, 여백, 글자 크기도 오버레이 토큰으로 정합니다. `toast_container_light`/`toast_container_dark`와 `toast_content_light`/`toast_content_dark`(ARGB, 0이면 디자인 시스템의 색), `toast_border_width`(dp, 값이 없으면 디자인 시스템의 선, 0이면 선 없음, 레코드에서는 0xFFFF가 값 없음), `toast_padding_horizontal`/`toast_padding_vertical`(dp, 0이면 디자인 시스템의 값), `toast_font_size`/`toast_line_height`(sp, 0이면 디자인 시스템의 값)입니다. 렌더러는 자신이 정한 색 구성표에 따라 밝은 쪽이나 어두운 쪽 색을 쓰므로, 메시지는 두 구성표에서 모두 페이지와 반전된 색으로 그릴 수 있습니다. 새 태그나 번호는 없고 `SetOverlayTokens`(명령 태그 27)의 페이로드가 28바이트에서 56바이트로(머리까지 세면 레코드가 32바이트에서 60바이트로) 늘어 스키마 해시가 움직입니다. 수용 기준: (가) 토큰이 정해진 오프셋으로 레코드를 오가며 값이 그대로 돌아옵니다(fr74_toast_style_tokens_round_trip). (나) 데스크톱 렌더러에서 Ember의 값(먹색 채움, 흰 글자, 테두리 0, 여백 16/10, 13/20)을 준 메시지가 그 값으로 그려지고 어두운 구성표에서는 어두운 쪽 채움으로 그려지며, 아무 값도 주지 않은 토큰은 지금의 메시지와 픽셀 단위로 같습니다(fr74_toast_style_tokens_draw). (다) Android와 iOS는 공유하는 HostMessages.kt로 같은 토큰을 그립니다.

### FR-75 텍스트 필드 타이포그래피와 아이콘 버튼 레이아웃 제어 (`Draft`, 이슈 #507)

요청한 쪽: darkpyonix-ember(#739, #740, `docs/DESIGN.md` §2, §4.1). Ember NFR-L3은 여러 OS에서 동일한 컴포저와 버튼 모양을 필요로 합니다. `HostTextField`는 타이포그래피와 내부 여백을 테마 기본 규칙(`theme.rules.field`)에서 파생하고, `HostButton`은 명시적 크기를 가진 아이콘 버튼에도 테마 버튼의 최소 높이와 여백을 강제 적용하여 전역 테마 변경 시 컴포저 플레이스홀더와 플러스 버튼의 위치와 크기가 달라지는 문제가 있었습니다. 이 항목은 텍스트 필드의 명시적 타이포그래피와 내용 여백 제어, 아이콘 버튼의 크기 존중 레이아웃을 제공합니다.

- **TextField 타이포그래피**: `TextFieldScope`에 `font_size`, `font_weight`, `line_height`, `letter_spacing`, `color` 빌더 메서드를 제공하여 테마 기본값에 의존하지 않고 명시적 텍스트 스타일을 지정할 수 있습니다.
- **TextField 내용 여백과 높이**: 노드에 명시적 높이(`Modifier.height`, `size`, `fill_max_height`)가 지정된 경우 테마 최소 높이 강제를 건너뛰며, `Modifier.padding`이 지정된 경우 해당 여백을 필드 장식 상자 내부의 내용 여백으로 적용합니다.
- **아이콘 버튼 레이아웃 제어**: 텍스트 없이 아이콘만 가진 버튼(`wordless`)에 명시적 크기(`Modifier.size`, `width`, `height`)가 지정된 경우, 테마 최소 높이(`minHeight`) 강제를 건너뛰고 내부 여백을 0dp로 처리하여 지정된 크기를 유지합니다. 또한 `corner_radius` 등 자체 모양 지정 시 해당 모양을 클리핑 및 테두리에 적용합니다.

수용 기준:
1. `TextField`가 명시적 타이포그래피 속성을 인코딩하여 렌더러로 전달합니다(시험 이름 fr75_text_field_typography_round_trips).
2. `TextField`에 명시적 여백이나 높이가 지정되면 렌더러가 지정된 여백과 높이를 적용합니다(시험 이름 fr75_text_field_honors_content_padding_and_height).
3. 명시적 크기를 가진 아이콘 버튼이 테마의 최소 높이에 의해 확장되지 않고 지정된 크기로 렌더링됩니다(시험 이름 fr75_icon_button_honors_explicit_size).
4. **Button의 내용 여백**(이슈 #789, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `ui::Button`에 `content_padding(horizontal, vertical)`이 있습니다. 버튼 가장자리와 라벨 사이의 여백(dp)을 그 버튼에만 정하며, 디자인 시스템의 라벨 여백을 대신합니다. 새 속성이나 태그는 없고 스키마 해시도 움직이지 않습니다: 값은 기존 `PaddingEach` 수정자로 나가고, 렌더러는 `Button`의 `PaddingEach`를 버튼 안쪽 여백으로 읽으며 바깥 체인에는 적용하지 않습니다. `Padding`과 `PaddingRole`은 지금처럼 버튼 바깥 여백입니다. 부르지 않으면 아무것도 보내지 않아 지금과 같은 모양입니다. 바뀌는 동작: `Button`에 `PaddingEach`를 바깥 여백으로 직접 보내던 Host는 이제 그 여백을 버튼 안쪽에서 얻습니다. `content_padding(12.0, 6.0)`은 `PaddingEach(12, 6, 12, 6)`을 보내고 `Modifier.padding`과 함께 써도 둘 다 나갑니다(`fr75_button_content_padding_is_sent_as_the_four_sided_padding`, `fr75_button_content_padding_leaves_the_padding_around_it`). 부르지 않은 Button은 여백 수정자를 보내지 않습니다(`fr75_button_without_content_padding_sends_no_padding`). 가로 12dp를 준 Button의 라벨은 양쪽 가장자리에서 12dp에 놓이고 버튼의 위치는 바뀌지 않습니다(`fr75_button_content_padding_sets_the_room_round_its_label`). 주지 않은 Button의 라벨 여백은 디자인 시스템의 값입니다(`fr75_button_without_content_padding_keeps_the_design_system_padding`).

### FR-76 `FlowRow`: 줄이 넘치면 다음 줄로 흐르는 행 (`Agreed`, 이슈 #521)

요청한 쪽: darkpyonix-ember(목업 `.seg`, `flex-wrap: wrap`, 간격 8px). 지금은 줄을 바꾸는 행이 없어서, 390dp에서 행이 옆으로 스크롤되거나(고른 항목이 화면 밖으로 나갑니다) 앱이 글자 폭을 어림해 줄을 직접 나눕니다. 어림이 실제 폭과 다르면 줄 나눔이 틀립니다.

- 새 위젯 `FlowRow`(위젯 종류는 추가 전용으로 맨 끝에 더합니다). Compose의 `FlowRow`입니다. 자식을 실제로 잰 폭으로 한 줄에 놓고, 다음 자식이 남은 폭에 들어가지 않으면 다음 줄에 놓습니다.
- 속성: `horizontal_spacing(dp)`(한 줄 안의 자식 사이), `vertical_spacing(dp)`(줄 사이), `horizontal_alignment`(`Start`/`Center`/`End`, 기본 `Start`), `vertical_alignment`(한 줄 안의 세로 정렬, 기본 `Top`), `max_items_in_each_row`(선택).
- 한 자식이 혼자 한 줄 폭보다 넓으면 그 줄을 혼자 차지하고 줄 폭에 맞게 잽니다(넘치지 않습니다).
- 고정된 Compose가 `FlowRow`를 아직 실험 API로 표시하면, 그 호출은 어댑터 파일 하나에만 둡니다(NFR-6).
- 스키마 해시가 움직입니다. 경계 함수는 늘지 않습니다(PR-2).

수용 기준.
1. 폭 390dp에서 너비가 다른 칩 8개가 간격 8dp로 줄을 바꿔 놓이고, 어느 칩도 행 밖으로 나가지 않습니다(fr76_flow_row_wraps_by_measured_width).
2. 줄 사이 간격이 `vertical_spacing`과 같습니다(fr76_flow_row_spacing).
3. 같은 트리가 macOS, Windows, Linux, iOS, Android, 웹에서 같은 줄 나눔을 냅니다(글자 폭이 같은 글꼴일 때)(fr76_flow_row_same_on_every_target).

### FR-77 `Popover`: 노드에 붙어 열리는 떠 있는 상자 (`Agreed`, 이슈 #313)

요청한 쪽: darkpyonix-ember(작성창의 모델 고르기, 필터, 편집기의 ... 메뉴). `Menu`(FR-64)는 항목 의미를 가지므로 임의 내용을 담는 새 위젯이 필요합니다. dioxus-compose FR-21.9가 이 위젯 위에 섭니다.

- 새 위젯 `Popover`(위젯 종류는 추가 전용). 자식 0은 기준점(anchor)이고 늘 그려집니다. 자식 1 이후가 떠 있는 내용입니다.
- 속성: `Open`(bool, Host가 소유합니다), `Placement`(`Top`/`Bottom`/`Start`/`End`, 기본 `Bottom`), `Align`(`Start`/`Center`/`End`, 기본 `Start`), `OffsetDp`(기준점과의 간격, 기본은 디자인 시스템 토큰), `Scrim`(bool, 기본 false).
- 배치 규칙은 Renderer의 것입니다. 창 안에 들어가지 않으면 반대쪽으로 뒤집고(flip), 그래도 넘치면 창 가장자리 안으로 밀어 넣습니다(shift). 내용 크기는 내용이 정하고, 창보다 크면 창 크기에서 여백을 뺀 만큼으로 줄어듭니다.
- 바깥을 누르거나 Escape를 누르면 `OnDismiss`가 한 번 갑니다(21.3.2와 같은 규칙, 맨 위 오버레이 하나만). `Open`은 Host가 바꿉니다.
- 열리면 포커스가 내용 안으로 가고, 닫히면 연 노드로 돌아갑니다(21.3.2).
- 표면은 디자인 시스템의 오버레이 토큰(FR-74)을 씁니다. `Modifier::Material`이 붙으면 그 재질을 씁니다. 그림자, 모양, 테두리는 내용 노드의 수정자로 바꿀 수 있습니다.
- 접근성: 내용은 대화상자가 아닌 팝업 그룹으로 노출됩니다.
- Compose `Popup`과 `PopupPositionProvider`(안정 API)로 그립니다.

구현에서 정한 것():

- `Scrim`은 Popover에서 bool 또는 `Paint`입니다. true이면 디자인 시스템(또는 오버레이 토큰)의 스크림을, `Paint`이면 그 색을 씁니다. 스크림을 누르는 것은 바깥을 누르는 것과 같습니다.
- 노드의 수정자는 떠 있는 상자에 적용됩니다(Dialog와 같습니다). 부모가 주는 것(행의 `Weight`)은 기준점에 적용됩니다.
- 창 가장자리와의 여백은 `SpaceRole.Sm`, `OffsetDp`의 기본값은 `SpaceRole.Xs`입니다.
- 닫히면 포커스는 열기 전에 포커스를 가졌던 컨트롤로 돌아가고, 그런 컨트롤이 없으면 기준점으로 갑니다.
- 표면은 `ContainerRole.Menu`와 오버레이 토큰의 `popup_*` 값을 씁니다. 새 컨테이너 역할은 없습니다.
- **메뉴를 담은 `Popover`의 키보드**(이슈 #810, [leader, provisional] (darkpyonix leader, 2026-11-15)). `Popover` 자신이나 내용 안의 노드가 `Role::Menu`를 선언했거나 내용 안에 `Role::MenuItem` 노드가 있으면(중첩된 `Popover`, `Menu`, `Dialog`, `Sheet` 안은 내려가지 않습니다) 메뉴로 봅니다. `Role::MenuItem` 노드가 있으면 그 노드들이 트리 순서대로 항목이고, 없으면 `Role::Menu`를 선언한 노드의 직접 자식들이 항목입니다. 열릴 때 선택된 항목(`MenuItem::selected` 또는 `SemanticsState::selected(true)`)으로, 없으면 첫 포커스 가능한 항목으로 포커스가 가고, 위·아래 화살표(양 끝에서 순환하며 구분선과 비활성 항목을 건너뜀), Home·End, Enter·Space가 FR-64의 메뉴 키보드 규칙과 똑같이 동작합니다. Escape는 `OnDismiss`를 한 번 보내고 포커스를 연 노드로 돌려주며, 이 키들은 Host로 새지 않습니다.

#### 77.1 옆 상자: 기준점과 다른 상자 옆에 열기 [leader, 2026-12-04, 이슈 #1178]

요청한 쪽: darkpyonix-ember(FR-L10.4, 홈 작성창의 칩에서 여는 메뉴). 메뉴의 x는 칩의 시작 가장자리에서 오지만, y는 칩이 아니라 칩을 감싼 작성창 카드의 아래 8 dp입니다. 아래에 자리가 없으면 카드 위 8 dp로 갑니다. 지금 `Popover`는 기준점 하나로 뒤집고 밀어 넣으므로 "카드 위"를 말할 수 없고, 앱은 좌표를 스스로 정하지 않습니다.

- 속성 `PopoverSideBox`(정수, 노드 id). 0이거나 없으면 없음이고, 어느 노드에도 없는 id나 아직 그려지지 않은 노드도 없음으로 읽습니다. 다시 그리는 중인 화면이 막 사라진 노드를 가리킬 수 있기 때문입니다(`ActiveDescendant`와 같은 규칙).
- Rust API는 `Popover`의 `side_box: &FocusHandle`입니다. 상자 위젯에 `focus_handle = &handle`을 주고 `Popover`에 `side_box = &handle`을 줍니다. 묶이지 않은 핸들은 아무것도 보내지 않습니다. 핸들을 묶어도 상자가 포커스를 받을 수 있게 되지는 않습니다.
- 상자가 있으면, `Placement`가 말하는 쪽(`Top`과 `Bottom`이면 위와 아래, `Start`와 `End`이면 앞과 뒤)의 위치와 뒤집기는 기준점 대신 상자로 정합니다. 내용은 상자에서 `OffsetDp`만큼 떨어지고, 그쪽에 자리가 없으면 상자의 반대쪽에서 `OffsetDp`만큼 떨어집니다. 그 쪽을 가로지르는 위치(`Align`)는 여전히 기준점으로 정합니다. 창 가장자리 안으로 밀어 넣는 규칙(shift)과 여백은 FR-77 그대로입니다.
- 상자는 조상이 아니어도 됩니다. 같은 창에 그려진 노드면 됩니다. 다른 창에 있거나 화면 밖이면 없는 것으로 봅니다.
- 상자가 움직이거나 크기가 바뀌면, 기준점이 그대로여도 같은 프레임에 다시 배치합니다.
- 배치는 모든 Renderer(macOS, Windows, Linux, Android, iOS, Web)가 같은 공유 코드(`HostPopover`)로 합니다. 경계 함수는 늘지 않고(PR-2) 스키마 해시가 움직입니다.

수용 기준(77.1).
7. 작성창 카드를 상자로, 그 안의 칩을 기준점으로 하고 `OffsetDp` 8로 열면, 내용의 위쪽 가장자리가 카드 아래 가장자리에서 8 dp 아래에 있고 왼쪽 가장자리가 칩의 시작 가장자리에 있습니다(fr77_1_popover_opens_below_the_side_box_at_the_anchors_edge).
8. 카드 아래에 자리가 없으면 내용의 아래쪽 가장자리가 카드 위쪽 가장자리에서 8 dp 위에 있고, x는 7과 같습니다(fr77_1_popover_flips_above_the_side_box).
9. 상자가 없거나, 0이거나, 없는 노드를 가리키면 배치가 FR-77의 수용 기준 1과 2와 같습니다(fr77_1_popover_without_a_side_box_places_by_its_anchor). 7부터 9는 배치 함수의 단위 시험으로 확인합니다.
10. Rust에서 묶인 핸들은 그 노드 id를 `PopoverSideBox`로 보내고, 묶이지 않은 핸들과 `side_box`가 없는 `Popover`는 이 속성을 보내지 않습니다(fr77_1_popover_side_box_sends_the_bound_node).
11. 같은 세 경우를 Android, iOS, Web Renderer의 시험 세트에서도 돌려 같은 위치를 얻고(fr77_1_popover_side_box_placement_on_android, fr77_1_popover_side_box_placement_on_ios, fr77_1_popover_side_box_placement_on_web), 데스크톱에서는 열린 상태에서 카드의 높이가 바뀌면 다음 프레임에 내용이 따라 움직입니다(fr77_1_popover_follows_the_side_box).

수용 기준.
1. 기준점 바로 아래 `OffsetDp`만큼 떨어져 내용이 열리고, 기준점의 시작 가장자리에 맞춥니다(fr77_popover_opens_below_anchor).
2. 창 아래쪽 끝의 기준점에서 열면 위로 뒤집힙니다. 오른쪽 끝에서 열면 창 안으로 밀려 들어옵니다(fr77_popover_flips_and_shifts).
3. 바깥 누름과 Escape가 각각 `OnDismiss`를 한 번 보냅니다(fr77_popover_dismisses_once).
4. 닫히면 포커스가 기준점으로 돌아갑니다(fr77_popover_restores_focus).
5. 창 크기가 바뀌면 다시 배치합니다(fr77_popover_follows_resize).
6. 메뉴를 담은 `Popover`를 열면 선택된 항목(없으면 첫 포커스 가능한 항목)에 포커스가 가고, 위·아래 화살표가 비활성 항목을 건너뛰며 양 끝에서 순환하고, Home·End가 처음과 끝 항목으로 옮기며, Enter와 Space가 현재 항목의 클릭을 한 번 보내고 키 이벤트가 Host로 새지 않습니다(fr77_popover_menu_arrow_keys_move_focus_and_activate_the_current_item, fr77_popover_menu_home_and_end_and_default_focus_on_first_item).

### FR-78 프로그램에서 클립보드 글자 읽기 (`Agreed`, 이슈 #546)

요청한 쪽: darkpyonix-ember(편집기 터미널의 붙여넣기: Command V, Control Shift V, bracketed paste, 여러 줄 경고). FR-73은 쓰기만 하므로 붙여넣기 단축키가 글자를 얻을 수 없습니다. FR-73과 같은 모양입니다.

- **Host API**: `compose_rust::clipboard::read_text(callback)`와 `use_clipboard().read_text()`(future)는 `Result<Option<String>, ClipboardError>`를 줍니다. 글자가 없으면 `Ok(None)`, 64 KiB를 넘으면 `Err(TooLong)`입니다(). 명령 레코드 하나(`ReadClipboard { request: u32 }`, 명령 태그 31)와 이벤트 하나(`ClipboardText { request: u32, text }`, 이벤트 태그 56)입니다. 경계 함수는 늘지 않고(PR-2) 스키마 해시가 움직입니다.
- 데스크톱에서는 권한을 묻지 않습니다. 웹에서는 브라우저가 묻는 권한을 따르고, 거부되면 "없음"이 옵니다.
- 크기 한도는 FR-73과 같은 64 KiB입니다. 넘는 글자는 잘라서 보내지 않고 오류로 알립니다(앱이 붙여넣기를 거절할 수 있게).
- Renderer는 글자를 로그에 남기지 않습니다(길이만).

수용 기준.
1. 가짜 클립보드에 "한글\n줄 🙂"을 넣고 읽으면 같은 글자가 같은 request 번호로 옵니다(fr78_read_clipboard_round_trips).
2. 클립보드가 비었거나 글자가 아니면 "없음"이 옵니다(fr78_empty_clipboard_reads_none).
3. 클립보드가 없는 환경에서도 이벤트가 한 번 오고("없음") 프로세스가 계속 돕니다(fr78_unavailable_clipboard_reads_none).

#### 78.1 TextField의 붙여넣기를 넣기 전에 묻기 (이슈 #1128)

요청한 쪽: dioxus-compose(#205, PR #323). 네이티브 `TextField`는 Command V, Control V와 문맥 메뉴의 붙여넣기를 Renderer 안에서 스스로, 동기로 처리합니다. Host는 그 뒤에 `TextChanged`로만 알게 됩니다. 위의 `read_text`로 읽은 답은 필드가 이미 붙여넣은 뒤에 오므로, `onpaste` 핸들러의 `prevent_default`가 네이티브 필드의 붙여넣기를 막지 못합니다. 브라우저는 막게 해 주고, 앱은 그것에 기댑니다(이진 데이터나 너무 큰 붙여넣기 거절, 글자를 다른 곳으로 보내는 터미널, 글자를 다듬는 필드).

FR-5의 TextField 아래가 아니라 여기에 둡니다. 다루는 것이 클립보드에서 읽은 글자이고, 크기 한도와 넘을 때의 규칙이 이 항목의 것이기 때문입니다. 필드는 그대로 비제어이고(FR-5, D5), 이 항목이 더하는 것은 붙여넣기 한 번에 대한 물음 하나입니다.

- **켜는 법.** 필드가 핸들러 속성 `OnPaste`(속성 232)를 가질 때만 Renderer가 붙여넣기를 가로챕니다. 없으면 아무것도 바뀌지 않고 이벤트도 가지 않습니다.
- **가로채는 길.** 단축키(macOS의 Command V, 그 밖의 Control V), 문맥 메뉴와 텍스트 도구 막대의 붙여넣기, 그리고 플랫폼의 다른 붙여넣기 길 가운데 Compose의 텍스트 필드가 같은 붙여넣기로 처리하는 것(Linux와 Windows의 Shift Insert, 접근성의 붙여넣기 동작)입니다. 모두 같은 하나의 물음으로 옵니다.
- **물음.** 필드는 넣기 전에 `PasteRequested`(이벤트 73, 페이로드 47 `Paste`) 하나를 그 핸들러에 보냅니다. 페이로드는 상태 단어(위 `read_status`의 1 글자, 2 너무 김), 글자의 UTF-8 바이트 길이, 글자(문자열 참조)입니다. 글자는 필드가 넣을 바로 그 일반 글자입니다.
- **크기.** 64 KiB를 넘으면 글자를 잘라서 보내지 않고 상태 2와 길이만 보냅니다(위의 규칙과 같음). Host가 거절하지 않으면 필드는 글자 전체를 넣습니다.
- **답.** 핸들러의 동기 결과가 정합니다(PR-1, FR-12의 `KeyDown`과 같은 모양). 핸들러가 `consume`하면 붙여넣기를 버리고 필드의 글자와 선택은 그대로입니다. 그러지 않으면 평소처럼 넣습니다. Rust에서는 `on_paste(impl FnMut(PasteRequest))`이고, `PasteRequest`는 `text()`(`Result<&str, ClipboardError>`), `len()`, `consume()`을 줍니다.
- IME 조합 중인 글자는 이 길로 Rust에 가지 않습니다(D5). 조합은 붙여넣기가 아닙니다.
- Renderer는 붙여넣는 글자를 로그에 남기지 않습니다(길이만).

수용 기준.
1. `OnPaste`가 있는 필드에서 붙여넣기 단축키를 누르면, 글자가 필드에 들어가기 전에 `PasteRequested`가 클립보드의 글자를 싣고 한 번 갑니다(fr78_paste_requested_before_insert).
2. 핸들러가 거절하면(동기 결과 1) 필드의 글자와 선택이 바뀌지 않고 `TextChanged`도 가지 않습니다(fr78_refused_paste_leaves_field_unchanged).
3. 문맥 메뉴의 붙여넣기도 같은 `PasteRequested`를 한 번 보내고 같은 답을 따릅니다(fr78_context_menu_paste_asks_too).
4. `OnPaste`가 없는 필드는 지금처럼 붙여넣고 `PasteRequested`를 보내지 않습니다(fr78_field_without_on_paste_pastes_as_before).

### FR-79 앱 저장소: 앱만 쓰는 이름 붙은 값 (`Agreed`, 이슈 #529,)

소유자 결정(2026-11-13): Web의 저장은 (b)안입니다. compose-rust가 저장 API를 주고, Web에서는 브라우저 저장소, 네이티브에서는 파일을 씁니다. notepad와 todo는 모든 대상에서 이 API를 씁니다(INTENT D26).

앱이 다음 실행까지 남겨야 하는 상태(할 일 목록, 쓰다 만 글, 설정)를 둘 곳이 필요합니다. 지금 샘플은 `std::fs`와 `HOME`, `temp_dir()`로 스스로 경로를 만들고, 그 길은 `wasm32-unknown-unknown`에서 오류를 내거나 패닉합니다(#529). 이 항목은 모든 플랫폼에서 같은 코드로 쓸 수 있는 저장 API 하나를 정합니다.

**사용자의 파일은 이 항목의 것이 아닙니다.** 사용자가 고른 파일을 읽고 쓰는 길은 FR-72(파일 대화상자와 72.9의 `PickedFile`)입니다. 이 저장소는 앱만 보는 자리이고, 사용자가 파일 관리자에서 찾을 것을 기대하지 않는 데이터를 둡니다.

#### 79.1 Host API

```rust
pub mod storage {
    pub const MAX_KEY_BYTES: usize = 128;
    pub const MAX_VALUE_BYTES: usize = 16 * 1024 * 1024;

    pub fn read(key: impl Into<String>)
        -> impl Future<Output = Result<Option<Vec<u8>>, StorageError>> + 'static;
    pub fn read_string(key: impl Into<String>)
        -> impl Future<Output = Result<Option<String>, StorageError>> + 'static;
    pub fn write(key: impl Into<String>, value: impl Into<Vec<u8>>)
        -> impl Future<Output = Result<(), StorageError>> + 'static;
    pub fn remove(key: impl Into<String>)
        -> impl Future<Output = Result<(), StorageError>> + 'static;
    pub fn keys() -> impl Future<Output = Result<Vec<String>, StorageError>> + 'static;

    #[non_exhaustive]
    pub enum StorageError {
        /// 키가 79.3의 규칙에 맞지 않습니다. 아무것도 읽거나 쓰지 않았습니다.
        InvalidKey,
        /// 값이 `limit`를 넘습니다. 쓰지 않았고, 잘라서 쓰지도 않았습니다.
        TooLarge { len: usize, limit: usize },
        /// 플랫폼의 할당량이나 디스크가 찼습니다. 앞의 값은 그대로입니다.
        QuotaExceeded,
        /// 이 실행에는 저장소가 없습니다(앱 식별자가 없음, 데이터 폴더를 알 수 없음,
        /// 브라우저가 저장소를 막음). 원인을 사람이 읽을 문장으로 담습니다.
        Unavailable(String),
        /// `read_string`이 읽은 값이 UTF-8이 아닙니다.
        NotUtf8,
        /// 그 밖의 입출력 실패. 플랫폼이 준 설명을 담습니다.
        Io(String),
    }
}
```

- **모든 플랫폼에서 async입니다.** Web에서 `with_worker`는 일을 그 자리에서 돌리는 동기 클로저이고(PR-3의 Web 절), IndexedDB는 메인 스레드에서 동기로 쓸 수 없습니다. 그래서 저장 연산은 `with_worker` 안에서 부르는 동기 함수가 될 수 없고, 결과는 future로 옵니다. 같은 이유로 `with_worker`의 클로저 안에서는 이 API를 쓰지 않습니다.
- **연산은 future를 돌려주는 함수이고, `async fn`이 아닙니다.** `async fn`은 처음 await될 때까지 아무것도 하지 않습니다. 그러면 기다리지 않고 잇달아 부른 연산이 부른 순서대로 놓이지 않고, 아래의 같은 키 순서(79.8 기준 4)를 지킬 수 없습니다. 그래서 연산은 함수를 부르는 그 자리에서 순서 목록에 들어가고, 돌려받은 future는 그 결과를 기다릴 뿐입니다.
- **UI 스레드에서 부릅니다.** composition, 이펙트(`launched_effect`, 코루틴 스코프의 `launch`), 이벤트 핸들러에서 부르고 await합니다. future는 `Send`가 아니고, 완료는 UI 스레드에서 일어납니다. 워커 스레드에서 직접 부르는 길은 두지 않습니다. Web에는 워커가 없으므로, 같은 코드가 모든 플랫폼에서 돌게 하려는 것입니다.
- 없는 키를 읽으면 `Ok(None)`입니다. 오류가 아닙니다. 첫 실행에는 값이 없기 때문입니다.
- `keys()`는 이 앱의 키를 사전순으로 돌려줍니다.
- **같은 키에 대한 연산은 부른 순서대로 적용됩니다.** `write(k, a)` 뒤에 부른 `read(k)`는, 앞의 future를 기다리지 않았더라도 `a`를 봅니다. 서로 다른 키 사이의 순서는 약속하지 않습니다.
- **쓰기는 원자적입니다.** 쓰기 도중 프로세스가 죽거나 전원이 나가도, 다음 실행에서 읽는 값은 앞의 값 전부이거나 새 값 전부입니다. 반쯤 쓴 값은 없습니다.
- 한 앱의 프로세스나 탭이 둘이면 같은 키에 대해 나중에 끝난 쓰기가 남습니다. 서로에게 바뀌었다고 알리지 않습니다.

#### 79.2 앱 식별자

- 저장소는 **앱 식별자**마다 하나입니다. 식별자는 `LaunchBuilder::new().identifier("dev.darkpyonix.composerust.samples.todo")`로 앱이 명시합니다. 값은 그 앱의 `Dioxus.toml`에 있는 `[bundle] identifier`와 같아야 하고, 샘플마다 시험이 그것을 확인합니다(79.8 기준 11).
- **식별자를 다른 곳에서 짐작하지 않습니다.** 번들 식별자, 패키지 이름, 실행 파일 이름으로 대신하지 않습니다. 같은 앱이 번들로 실행했는지 개발용 실행 파일로 실행했는지에 따라 다른 저장소를 보게 되고, Web에는 번들이 없기 때문입니다. compose-rust의 빌드 스크립트가 앱의 `Dioxus.toml`을 읽는 길도 버렸습니다. 의존 크레이트의 빌드 스크립트는 앱의 매니페스트 폴더를 확실히 알 수 없습니다.
- **식별자가 없으면 저장소가 없습니다.** 모든 연산이 `Unavailable`을 돌려주고, 그 문장은 `LaunchBuilder::identifier`로 식별자를 정하라고 알려 줍니다. 패닉하지 않고, 저장소를 쓰지 않는 앱은 아무것도 정하지 않아도 됩니다.
- **Web에서 식별자가 반드시 필요한 이유**: 가이드 사이트의 샘플 페이지들(FR-22.7)은 한 출처(origin)에 있습니다. 브라우저 저장소는 출처마다 하나라서, 식별자로 나누지 않으면 todo와 notepad가 서로의 키를 봅니다.
- 식별자는 `[A-Za-z0-9.-]`로만 이루어진 1-255바이트여야 합니다. 폴더 이름과 데이터베이스 이름에 그대로 쓰기 때문입니다. 어기면 `launch`가 시작하기 전에, 패닉이 아니라 무엇이 틀렸는지 말하는 오류 문장을 내고 0이 아닌 종료 코드로 끝납니다.

#### 79.3 키와 크기

- 키는 1-128바이트이고, 소문자 `a-z`, 숫자, `-`, `_`, `.`만 씁니다. `.`으로 시작할 수 없습니다. 대소문자를 가리지 않는 파일 시스템(macOS, Windows의 기본)에서 두 키가 한 파일이 되지 않게 하고, 키를 바꾸지 않고 그대로 파일 이름으로 쓰기 위해서입니다. 어기면 `InvalidKey`이고 입출력은 일어나지 않습니다.
- 값 하나는 `MAX_VALUE_BYTES`(16 MiB)까지입니다. 넘으면 `TooLarge`이고 쓰지 않습니다. 이 저장소는 앱 상태를 위한 것이고, 값을 메모리에 한 번에 올려 경계를 넘기는 모양이라 상한을 둡니다. 더 큰 것은 FR-72의 파일로 둡니다. 값을 나눠 읽고 쓰는 길은 두지 않습니다.
- 전체 크기에는 compose-rust가 상한을 두지 않습니다. 플랫폼의 한도(디스크, 브라우저 할당량)에 닿으면 `QuotaExceeded`입니다.

#### 79.4 데이터가 사는 곳

| 플랫폼 | 위치 | 누가 씁니까 |
|---|---|---|
| macOS | `~/Library/Application Support/<식별자>/storage/<키>` (샌드박스 앱은 `HOME`이 컨테이너라 같은 식이 컨테이너 안을 가리킵니다) | Host 워커, `std::fs` |
| Linux | `$XDG_DATA_HOME/<식별자>/storage/<키>`, 없으면 `~/.local/share/<식별자>/storage/<키>` | Host 워커 |
| Windows | `%APPDATA%\<식별자>\storage\<키>` (FR-43의 확대 수준과 같은 루트) | Host 워커 |
| iOS | `$HOME/Library/Application Support/<식별자>/storage/<키>` (iOS의 `HOME`은 앱 컨테이너입니다) | Host 워커 |
| Android | `Context.getFilesDir()/compose-rust/storage/<키>` | Host 워커. 경로는 Renderer가 알려 줍니다(아래) |
| Web | IndexedDB 데이터베이스 `compose-rust/<식별자>`, 객체 저장소 `values`, 키는 그대로 | Renderer(Kotlin/Wasm) |

- **경로는 Host가 셉니다. Android만 예외입니다.** 데스크톱과 iOS는 환경 변수(`HOME`, `XDG_DATA_HOME`, `APPDATA`)로 정해지므로 Rust가 플랫폼 함수를 부르지 않습니다(손으로 쓴 FFI가 없습니다). Android의 앱 파일 폴더는 `Context`만 알므로, Renderer가 시작할 때 첫 프레임 전에 이벤트 `StorageLocation { path }`(이벤트 태그 59)를 한 번 보냅니다. `path`는 앱 파일 폴더(`Context.getFilesDir()`) 그 자체이고, Host가 그 뒤에 `compose-rust/storage`를 붙여 위 표의 자리를 만듭니다. 그 전에 시작된 저장 연산은 그 이벤트가 올 때까지 기다립니다. 다른 플랫폼의 Renderer는 이 이벤트를 보내지 않습니다.
- **개발과 시험용 덮어쓰기**: 환경 변수 `COMPOSE_RUST_STORAGE_DIR`가 있으면 네이티브에서는 그 폴더가 `<...>/storage`를 대신합니다. 시험이 사용자의 실제 데이터를 건드리지 않게 하려는 것입니다.
- **확대 수준(FR-43)과는 다른 자리입니다.** FR-43의 값은 Renderer가 가진 UI 로컬 상태(D5)이고 Renderer가 저장합니다. 이 항목의 값은 앱의 도메인 상태이고 Host가 저장합니다(PR-3). 둘은 섞이지 않습니다.

**Web에서 IndexedDB를 고른 이유.**
- `localStorage`는 동기라 `with_worker`의 그 자리 실행과 맞아 보이지만, 출처마다 약 5 MB이고 글자만 담으며(바이트는 base64로 33% 커집니다), 읽고 쓰는 동안 페이지를 멈춥니다. 같은 출처의 모든 샘플이 그 5 MB를 나눠 씁니다. FR-43의 확대 수준처럼 작은 값에는 맞지만 앱 데이터에는 작습니다.
- OPFS(Origin Private File System)는 키를 파일로 두는 모양이 네이티브와 같아 끌립니다. 그러나 빠른 동기 접근(`createSyncAccessHandle`)은 Web Worker 안에서만 되고, PR-6의 메모리 모델에는 Worker가 없습니다. 메인 스레드에서 쓰려면 `createWritable()`이 필요한데, 엔진마다 들어온 시기가 늦고 다릅니다.
- IndexedDB는 세 엔진 모두 메인 스레드에서 오래전부터 되고, `ArrayBuffer`를 그대로 담으며, `put` 한 번이 트랜잭션 하나라 원자적이고, 할당량이 출처 저장소(디스크의 일정 비율)입니다. 그리고 `put`은 값을 **호출하는 그 자리에서** 복제(structured clone)하므로, Renderer가 배치 버퍼를 놓기 전에 바이트를 넘길 수 있습니다(79.5).
- **`navigator.storage.persist()`는 부르지 않습니다.** Chromium은 대개 묻지 않고 허락하지만 Firefox는 사용자에게 묻고, 샘플이 저장을 위해 권한 창을 띄우는 것은 맞지 않기 때문입니다. 그래서 브라우저는 이 저장소를 "best-effort"로 다루고, 공간이 모자라면 지울 수 있습니다. 사생활 보호 창에서는 창이 닫힐 때 사라집니다. 둘 다 앱이 바꿀 수 없는 브라우저의 규칙이고, 가이드가 그렇게 적습니다.

#### 79.5 경계를 넘는 방법

**네이티브에서는 경계를 넘지 않습니다.** 저장 연산은 Host 안의 일입니다. compose-rust가 Host 워커에서 파일을 읽고 쓰고, 결과를 UI 스레드의 future로 돌려줍니다(PR-3). 같은 키의 순서(79.1)를 지키기 위해 compose-rust는 저장소 전용 워커 하나와 그 앞의 순서 목록을 둡니다. 이 목록은 Host 안의 것이고 경계 위의 큐가 아닙니다(PR-1, FR-36의 알림 대기열과 같습니다). 쓰기는 같은 폴더의 임시 파일에 쓰고 `sync_all` 뒤 `rename`으로 바꿉니다(Windows의 `std::fs::rename`도 기존 파일을 바꿉니다). 시작할 때 남은 임시 파일은 지웁니다.

**Web에서는 FR-72, FR-78과 같은 요청과 결과의 모양입니다.** 새 경계 함수는 없습니다(PR-2). Rust는 브라우저 함수를 import하지 않습니다. `wasm_bindgen`도, 손으로 쓴 JS도 없고, IndexedDB를 부르는 것은 Renderer의 Kotlin(`renderer/web/src/WebStorage.kt`, `WebClipboard.kt`와 같은 자리)입니다. Renderer가 플랫폼 API를 부르는 것은 macOS Renderer가 `NSSavePanel`을 부르는 것과 같은 일이고, FR-7이 막는 것은 Rust와 Kotlin 사이의 손으로 쓴 접착입니다.

- 명령 `StorageCall`(명령 태그 32): 머리, `request: u32`, `op: u16`(`Read=1`, `Write=2`, `Remove=3`, `Keys=4`), 예약 `u16`, 문자열 `store`(앱 식별자), 문자열 `key`(`Keys`에서는 길이 0), 바이트 `data`(`Write`에서만, 나머지는 길이 0). 바이트는 `RegisterAsset`(FR-16.2)처럼 레코드 뒤 문자열 영역에 놓입니다.
- 이벤트 `IoAnswer`(이벤트 태그 57): 공통 머리 16바이트(`node_id = 0`, `handler_id = 0`), `request: u32`, `status: u32`, 바이트 `data: (offset, len)`. `Read`는 값을, `Keys`는 키들을 NUL로 이은 것을 싣고, `Write`와 `Remove`는 길이 0입니다. `TooLarge` 답은 값 대신 그 값의 길이를 4바이트 little-endian으로 `data`에 싣습니다. FR-72.9의 파일 연산도 같은 이벤트로 답합니다.
- 이벤트 `StorageLocation`(이벤트 태그 59): 공통 머리 16바이트(`node_id = 0`, `handler_id = 0`), 문자열 `path`(앱 파일 폴더. Host가 `compose-rust/storage`를 붙입니다). Android Renderer만 보냅니다(79.4).
- `status`는 닫힌 열거형입니다. `Ok=1`, `NotFound=2`, `QuotaExceeded=3`, `Unavailable=4`, `PermissionDenied=5`, `Failed=6`, `ReadOnly=7`, `TooLarge=8`. 모르는 값은 `ProtocolError`입니다. `op`도 같습니다.
- **요청마다 `IoAnswer`는 정확히 하나입니다.** FR-72.2와 같은 규칙이고 같은 이유입니다. 기다리는 future를 풀 수 있어야 합니다. 이미 기다리는 `request`를 다시 보내면 `ProtocolError`가 한 번 오고 앞 요청은 영향을 받지 않습니다. 답을 받기 전에 그 future를 기다리던 composition이 떠나도 답은 하나 오고, Host는 그것을 버립니다.
- **Web에서 쓰기와 읽기는 각각 값을 두 번 복사합니다.** 쓰기에서는 Renderer가 배치를 적용하는 그 호출 안에서 공유 메모리 위의 `data`를 `slice()`로 떼어 내는 것이 한 번, `put`의 structured clone이 그것을 브라우저의 저장 버퍼로 가져가는 것이 한 번입니다. 공유 메모리를 가리키는 `Uint8Array` 뷰를 그대로 `put`에 넘기지 않는 이유는, structured clone이 뷰가 보는 부분이 아니라 뒤의 버퍼 전체, 곧 wasm 메모리 전부를 복사하기 때문입니다. `slice()`는 Host가 호출이 끝난 뒤 그 메모리에 다시 쓸 수 있으므로 어차피 그 호출 안에서 해야 합니다.
- 읽기에서는 IndexedDB가 준 값을 Renderer가 Kotlin 쪽으로 옮기는 것이 한 번, 그것을 이벤트 버퍼에 써서 `dispatch_event`를 부르는 것이 한 번입니다. 그 뒤로 Host는 제자리에서 읽습니다. 두 방향 모두 Rust와 Kotlin 사이의 복사는 없습니다(PR-6).
- 측정: 미측정. develop의 웹 빌드에서 notepad/todo가 저장소를 쓰게 된 뒤 값 크기별 시간을 여기에 적습니다.
- **4 KiB를 넘는 답은 이슈 #583에 달려 있습니다.** Web의 이벤트 버퍼는 지금 4096바이트로 고정이고, 그보다 큰 이벤트를 나르는 규칙은 #583이 정합니다. 이 항목은 그 규칙을 따로 정하지 않습니다. #583이 들어오기 전에는 답이 버퍼에 들어가지 않으면 Renderer는 값 대신 값의 길이(4바이트 little-endian)를 실은 `TooLarge` 답 하나를 보내고(요청마다 답 하나), Host는 `StorageError::TooLarge { len, limit }`로 알립니다. `limit`는 그 답이 실을 수 있던 크기입니다. 조용히 잃지 않습니다.
- 연산이 끝나면(성공이든 실패든) Renderer는 Promise가 풀린 그 작업 안에서 `IoAnswer`를 보냅니다. future는 그 `dispatch_event` 안에서 깨어나고, 그것을 기다리던 코드는 그 호출이 만드는 배치에 반영됩니다.
- 네이티브 Renderer는 `StorageCall`을 받을 일이 없습니다. 받으면 `Unavailable`로 답합니다(요청마다 답 하나라는 규칙).
- 이 항목이 더하는 것은 명령 하나, 이벤트 둘, 열거 둘입니다. 속성 태그는 쓰지 않습니다. 새 `EventPayloadType`이 생기고 스키마 해시가 바뀝니다. 기존 태그와 레코드는 바뀌지 않습니다(PR-4의 추가 전용).

#### 79.6 스레드(PR-3)

- 네이티브: 파일 입출력은 언제나 Host 워커에서 돕니다. UI 스레드는 future를 만들고 완료를 받을 뿐 디스크를 기다리지 않습니다.
- Web: 입출력은 브라우저가 비동기로 합니다. UI 스레드를 멈추지 않으며, `with_worker`의 그 자리 실행(PR-3의 Web 절)에 기대지 않습니다. 그래서 Web에서도 저장은 페이지를 멈추지 않습니다.

#### 79.7 샘플

**todo**
- 지금은 `~/.sample-todo.tsv`(또는 `SAMPLE_TODO_FILE`이 가리키는 파일)를 `remember` 안에서 UI 스레드가 동기로 읽습니다. PR-3을 어기는 상태이고, Web에서는 목록이 새로 고침까지만 남습니다.
- 바뀐 뒤에는 `LaunchBuilder::identifier("dev.darkpyonix.composerust.samples.todo")`를 정하고, 키 `tasks.tsv`에 같은 TSV를 씁니다. 읽기는 `launched_effect`의 `storage::read_string("tasks.tsv").await`이고, 끝날 때까지 목록 자리에 불러오는 중임을 보여 빈 목록이 깜빡이지 않게 합니다. 쓰기는 `storage::write`이고, 새 스냅샷에 추월된 저장은 쓰지 않는 지금의 규칙을 그대로 둡니다. `SAMPLE_TODO_FILE`은 `COMPOSE_RUST_STORAGE_DIR`가 대신합니다. 이것으로 UI 스레드의 동기 읽기도 사라집니다.
- **예전 `~/.sample-todo.tsv`를 옮겨 오지 않습니다.** 샘플이고, 사용자 홈에 남은 점 파일을 읽는 코드를 샘플에 남기지 않으려는 것입니다.

**notepad**
- 지금은 시작 문서가 `temp_dir()/compose-rust-notepad.txt`이고, 경로를 한 줄 `TextField`에 손으로 적어 `with_worker` 안의 `std::fs`로 열고 저장합니다. 열린 여러 문서(선반)는 메모리에만 있습니다.
- 바뀐 뒤에는 `LaunchBuilder::identifier("dev.darkpyonix.composerust.samples.notepad")`를 정합니다.
  - "열기"는 `show_file_dialog(FileDialog::open_file().filter("Text", &["txt", "md"]))`와 결과의 `files()`(FR-72.9)이고, 받은 `PickedFile`의 `read()`로 읽습니다. "저장"은 지금 문서의 `PickedFile`이 `can_write_again()`이면 그 `write()`, 아니면 "다른 이름으로 저장"(`FileDialog::save().name(...)`)입니다. 경로를 적는 칸은 없애고 문서 이름(`name()`)을 제목에 보입니다. 네이티브에서는 `path()`를 도움말로 보입니다.
  - Web에서 저장이 `Download`가 되면 상태 줄에 이 브라우저는 파일에 바로 저장할 수 없어 내려받았다고 알립니다.
  - **세션은 저장소에 둡니다.** 키 `session`에 열린 문서들의 이름, 글, 저장되지 않았는지, 네이티브라면 경로를 담아, 글이 바뀐 뒤 잠깐 쉬면 씁니다. 다음 실행에서 되살립니다. 네이티브에서는 되살린 문서가 그 경로의 `PickedFile`을 다시 가집니다. Web의 핸들은 다시 불러온 페이지에서 사라지므로(FR-72.9), 되살린 문서는 글과 이름은 있고 다음 저장이 "다른 이름으로 저장"입니다.
  - `temp_dir()`로 시작 파일을 만드는 코드와 Web을 가르는 `cfg` 갈래는 없어집니다. 첫 실행은 빈 문서 하나입니다.
- 두 샘플 모두 모든 플랫폼에서 같은 코드입니다.

#### 79.8 수용 기준

1. `StorageCall`, `IoAnswer`, `StorageLocation`이 PR-4 프로토콜 벡터에 들어가 Rust와 Kotlin에서 같은 바이트로 왕복하고, 모르는 `op`와 `status`가 `ProtocolError`가 되며 프로세스가 죽지 않습니다(시험 이름 fr79_storage_records_round_trip_and_unknown_enums_are_errors, 미구현).
2. 경계 진입점 목록(PR-2)이 이 변경 전과 같습니다(시험 이름 pr2_boundary_surface_unchanged_by_storage, 미구현).
3. 쓴 값을 읽으면 같은 바이트이고, 없는 키는 `Ok(None)`이며, 지운 키는 다시 `Ok(None)`입니다. 한글과 NUL이 든 값도 그대로이고, `keys()`가 사전순입니다(시험 이름 fr79_write_then_read_returns_the_same_bytes, 미구현).
4. 같은 키에 `write(a)`, `write(b)`, `read`를 기다리지 않고 잇달아 부르면 `read`가 `b`를 봅니다(시험 이름 fr79_operations_on_one_key_apply_in_call_order, 미구현).
5. 규칙에 맞지 않는 키(대문자, `/`, `..`, `.`으로 시작, 빈 키, 129바이트)는 `InvalidKey`이고 파일이 생기지 않습니다(시험 이름 fr79_invalid_keys_are_refused_before_any_io, 미구현).
6. 16 MiB + 1바이트 값은 `TooLarge`이고 앞의 값이 그대로 남습니다(시험 이름 fr79_an_oversized_value_is_refused_and_the_old_value_stays, 미구현).
7. 쓰기 도중 프로세스가 죽은 뒤 다시 읽으면 앞의 값 전부이거나 새 값 전부입니다. 시험은 임시 파일만 쓴 상태와 `rename` 직후 상태를 각각 만들어 확인하고, 남은 임시 파일이 다음 시작에 지워지는 것도 봅니다(시험 이름 fr79_a_write_is_atomic_across_a_crash, 미구현).
8. 네이티브의 저장 연산이 UI 스레드에서 파일을 열지 않습니다. 시험은 입출력을 하는 스레드가 UI 스레드가 아님을 기록합니다(시험 이름 fr79_native_storage_io_runs_off_the_ui_thread, 미구현).
9. `COMPOSE_RUST_STORAGE_DIR`를 주면 그 아래에만 파일이 생기고, 각 플랫폼의 기본 위치 계산이 79.4의 표와 같습니다(시험 이름 fr79_storage_lives_in_the_platform_data_directory, 미구현).
10. 앱 식별자가 없는 실행에서 모든 연산이 `Unavailable`이고 패닉하지 않습니다. 규칙에 맞지 않는 식별자는 `launch`가 오류 문장과 함께 0이 아닌 코드로 끝냅니다(시험 이름 fr79_without_an_identifier_storage_is_unavailable, 미구현).
11. 저장소를 쓰는 샘플(todo, notepad)의 `LaunchBuilder::identifier` 값이 그 샘플 `Dioxus.toml`의 `[bundle] identifier`와 같습니다(시험 이름 fr79_sample_identifiers_match_their_bundle_identifier, 미구현).
12. Fake Renderer로, 요청마다 `IoAnswer`가 하나 오고, 기다리는 `request`를 다시 보내면 `ProtocolError`이며, 답을 받기 전에 composition이 떠나도 답은 하나이고 아무 일도 하지 않습니다(시험 이름 fr79_every_storage_request_gets_exactly_one_answer, 미구현).
13. Android에서 `StorageLocation`이 오기 전에 시작된 읽기가 그 이벤트 뒤에 끝나고, 그 경로 아래의 파일을 씁니다(시험 이름 fr79_android_storage_waits_for_its_location, 미구현).
14. Web: 같은 출처의 두 앱 식별자가 서로의 키를 보지 않습니다(시험 이름 fr79_web_identifiers_do_not_share_keys, 미구현). 할당량을 넘긴 쓰기가 `QuotaExceeded`이고 예외가 아닙니다(시험 이름 fr79_web_quota_is_reported_not_thrown, 미구현). Chromium에서 CI로 돌립니다.
15. Web: 4 KiB를 넘는 값(1 MiB)이 읽힙니다(시험 이름 fr79_web_reads_a_value_larger_than_the_event_buffer, 미구현). **이 기준은 이슈 #583이 들어와야 통과할 수 있고, 그 전에는 이 항목이 `Done`이 되지 않습니다.** #583 전에는 같은 읽기가 79.5대로 `TooLarge` 하나를 받는 것을 확인합니다(시험 이름 fr79_web_an_answer_over_the_event_buffer_is_too_large, 미구현).
16. todo의 목록이 다시 불러온 페이지에 남아 있습니다. CI가 `samples-web`의 todo 페이지에서 할 일을 더하고 페이지를 다시 불러 확인합니다(시험 이름 fr79_todo_list_survives_a_reload_on_the_web. 이 시험은 Web Renderer처럼 답하는 저장소를 둔 채 Host를 새로 만들어 다시 불러오기를 확인합니다. `samples-web` 페이지를 Playwright로 다시 부르는 CI 확인은 미구현).
17. notepad의 세션(열린 문서의 이름, 글, 저장되지 않음 표시)이 네이티브에서는 다시 실행한 뒤, Web에서는 다시 불러온 페이지에서 되살아납니다(시험 이름 fr79_notepad_restores_its_session).
18. 수동, Firefox와 Safari에서 14, 16, 17을 한 번씩 확인하고 기록합니다.

### FR-80 스크롤 컨테이너의 스크롤 명령과 스크롤 보고 (`Agreed`, 이슈 #591)

요청한 쪽: dioxus-compose의 HTML 경로(dioxus-compose#200: `element.scrollIntoView()`, `scrollTop`/`scrollLeft`의 읽기와 쓰기, `scrollTo`, dioxus-compose#179: `onscroll`). HTML 경로는 `overflow: auto`와 `overflow: scroll` 상자를 `ScrollColumn`과 `ScrollRow`로 그립니다. FR-62의 `ui::ScrollState`는 `ui` 위젯 전용의 속성 묶음(`Value`, `Determinate`, `Count`)과 dp 단위 `RangeRequested`로 한 축만 다루고, FR-38(#544)의 `SetScrollOffset`(명령 태그 30)과 `CodeScrolled`(이벤트 태그 55)는 `CodeEditor` 한 위젯의 세로축만 다룹니다. 이 항목은 **두 번째 어휘를 만들지 않고** #544의 레코드 모양(노드 id 뒤에 물리 픽셀 `f64`)을 그대로 넓혀, 어느 스크롤 컨테이너에나 쓰는 명령 둘과 이벤트 하나를 둡니다. 모든 변경은 **추가 전용**이고 기존 태그와 레코드는 바뀌지 않습니다.

**D5를 따릅니다.** 스크롤 위치는 Renderer의 것입니다. 명령은 요청이고(Renderer가 범위 안으로 자르고, 애니메이션으로 옮기거나, 사용자의 끌기나 플링 중이면 무시할 수 있습니다), 이벤트는 Renderer가 실제로 한 일의 보고입니다. Host는 위치의 주인이 되지 않습니다. 같은 프레임 안의 왕복은 없습니다. Renderer는 명령을 적용하려고 Host를 기다리지 않고, 보고는 그 명령이 들어온 프레임의 배치가 끝난 뒤에 나옵니다. 보고를 받아 다른 컨테이너를 맞추는 Host(#544의 나란한 두 편집기)는 한 프레임 늦게 따라가며, 그것이 정해진 비용입니다. 스크롤을 프레임마다 Host가 몰고 가는 길은 없습니다.

- **단위는 물리 픽셀(`f64`)입니다.** #544와 같습니다. Compose의 `ScrollState.value`와 `LazyListState`의 오프셋은 정수 물리 픽셀이 원래 단위이므로, dp로 바꿔 보내면 Renderer가 나누고 Host가 다시 곱하면서 값이 어긋나 `scrollTop = 120` 뒤에 읽은 값이 120이 아닌 일이 생깁니다. 물리 픽셀이면 Renderer가 보고한 값을 그대로 다시 보내도 같은 자리입니다. Host의 변환: CSS px(= dp)에서 물리 픽셀로는 `px = css_px × k × scale`이고, 보고를 읽을 때는 그 역입니다. `k`는 `ZoomChanged`(FR-43, 이벤트 태그 33)의 배율, `scale`은 `DensityChanged`(FR-43.1, 이벤트 태그 53)의 값이며 둘 다 그 컨테이너가 있는 창의 것입니다. 밀도나 배율이 바뀌면 Renderer는 내용의 같은 자리를 유지하고, 새 픽셀 값으로 보고를 한 번 보냅니다. FR-62의 dp 단위 와이어는 이 항목으로 바뀌지 않습니다.
- **적용되는 위젯.** `ScrollColumn`, `ScrollRow`, `LazyColumn`, `LazyRow`, `LazyGrid`, `CodeEditor`입니다. 주축은 `ScrollColumn`, `LazyColumn`, `LazyGrid`, `CodeEditor`가 y, `ScrollRow`, `LazyRow`가 x입니다. `CodeEditor`는 줄바꿈을 끈 경우(`SoftWrap`이 거짓) x로도 스크롤하고, 그 밖의 위젯의 교차축은 언제나 0입니다. 두 축으로 넘치는 HTML 상자는 HTML 경로가 이미 컨테이너 둘로 겹쳐 그리므로, Host는 축마다 그 축의 노드에 명령을 보냅니다.
- **명령 `ScrollTo`(명령 태그 35): 오프셋으로 스크롤.** 32바이트 고정 레코드(`tag=35, len=32`) 뒤에 `node_id: u32`, `item: u32`, `flags: u32`, `x_px: f64`, `y_px: f64`가 옵니다. `flags`의 비트 0은 `animate`, 비트 1은 `x_px`를 적용, 비트 2는 `y_px`를 적용입니다. 비트가 꺼진 축은 건드리지 않습니다(`scrollTop`만 쓰는 setter가 Host의 낡은 `scrollLeft`를 되돌려 보내지 않게). `item`은 Lazy 목록에서 오프셋을 재기 시작하는 항목 번호이며(Compose의 `scrollToItem(item, offset)`, 오프셋이 그 항목보다 길면 그만큼 더 나아갑니다), 다른 위젯에서는 0이어야 합니다. 축의 값은 그 축의 범위 `[0, max]`로 잘립니다. 음수나 범위 밖은 오류가 아닙니다(브라우저의 `scrollTop`과 같습니다).
- **명령 `ScrollIntoView`(명령 태그 36): 사각형을 보이게.** 52바이트 고정 레코드(`tag=36, len=52`) 뒤에 `node_id: u32`(움직일 컨테이너), `target: u32`, `target_kind: u16`, `align_x: u16`, `align_y: u16`, `flags: u16`, `rect_x_px: f64`, `rect_y_px: f64`, `rect_w_px: f64`, `rect_h_px: f64`가 옵니다.
  - `target_kind`: `Content=0`이면 사각형은 컨테이너 내용 좌표(오프셋 0일 때 내용의 왼쪽 위가 원점)이고 `target`은 0입니다. `Node=1`이면 `target`은 그 컨테이너의 자손 노드 id이고 사각형은 그 노드의 왼쪽 위 기준이며, 폭과 높이가 둘 다 0이면 그 노드 전체입니다. `Item=2`이면 `target`은 Lazy 목록의 항목 번호이고 사각형은 그 항목 기준이며, 폭과 높이가 0이면 항목 전체입니다. Lazy 목록은 내용 좌표가 없으므로 `Content`를 받지 않고, 다른 위젯은 `Item`을 받지 않습니다.
  - `align_x`, `align_y`: `Keep=0`(그 축은 움직이지 않음), `Start=1`, `Center=2`, `End=3`, `Nearest=4`입니다. `Nearest`는 사각형이 이미 다 보이면 움직이지 않고, 아니면 보이게 하는 가장 작은 이동을 하며, 사각형이 뷰포트보다 크면 `Start`와 같습니다. CSS의 `block`/`inline`과 같은 네 값이고, `scrollIntoView()`의 기본(`block: start`, `inline: nearest`)은 Host가 고릅니다. 교차축의 정렬은 그 축으로 스크롤하지 않는 위젯에서 아무 일도 하지 않습니다.
  - `flags`의 비트 0은 `animate`입니다.
  - 명령 하나는 컨테이너 하나를 움직입니다. 겹친 스크롤 컨테이너 안의 요소를 보이게 하는 Host(`scrollIntoView`가 모든 조상을 움직이는 것처럼)는 같은 배치에 안쪽 컨테이너부터 조상마다 하나씩 보내고, 각 사각형은 Host가 자기 레이아웃으로 그 컨테이너의 내용 좌표에서 계산합니다. `Node`나 `Item`의 대상이 지금 구성되어 있지 않으면(Lazy 목록의 화면 밖 자손 노드) 아무 일도 하지 않으며 오류가 아닙니다. 화면 밖의 Lazy 항목은 `Item`으로 가리킵니다.
- **요청의 규칙.** 같은 배치에서 만든 컨테이너에 보낸 요청은 처음 배치(측정)가 끝난 뒤 그 범위로 잘려 적용됩니다(HTML 경로가 상자를 만들면서 스크롤 위치를 되살리는 경우). 한 배치에 같은 노드로 여러 요청이 오면 순서대로 적용하며 결과는 마지막 요청과 같습니다. 진행 중인 애니메이션은 다음 요청이 대신합니다. 사용자가 끌거나 플링하는 동안의 요청은 무시합니다(Compose의 `MutatePriority.UserInput`이 이깁니다). 무시된 요청에도 보고는 실제 위치를 그대로 알립니다.
- **이벤트 `ScrollChanged`(이벤트 태그 60): 위치의 보고.** 72바이트 레코드(머리 16바이트, `item: u32@16`, `flags: u32@20`, `x_px: f64@24`, `y_px: f64@32`, `max_x_px: f64@40`, `max_y_px: f64@48`, `viewport_width_px: f64@56`, `viewport_height_px: f64@64`)입니다. `flags`의 비트 0은 `settled`(움직임이 끝남), 비트 1은 주축으로 뒤로 더 갈 수 있음, 비트 2는 앞으로 더 갈 수 있음이며, 모르는 비트는 Host에서 `ProtocolError`입니다. `max`와 뷰포트를 함께 실어 Host가 `scrollHeight`(= `max + viewport`)와 `clientHeight`를 따로 묻지 않게 합니다. Lazy 목록에서는 `item`이 처음 보이는 항목이고 주축 값은 그 항목 안의 오프셋이며, 전체 길이를 모르므로 주축 `max`는 `-1.0`입니다. 다른 위젯의 `item`은 0입니다.
- **옵트인은 노드마다입니다.** 핸들러 속성 `OnScrollChanged`(속성 태그 186)가 붙은 노드만 보고하고, `ObserveSize`처럼 구독 하나가 핸들러 하나입니다. 붙지 않은 노드는 아무것도 보내지 않고 비용도 없으며, 아무도 붙이지 않은 트리의 와이어는 지금과 한 바이트도 다르지 않습니다. 핸들러를 떼거나 노드가 없어지면 보고가 멈춥니다. 명령은 핸들러 없이도 쓸 수 있습니다.
- **보내는 때.** 핸들러가 붙은 노드의 처음 배치 뒤에 한 번(처음 값), 그 뒤로는 오프셋, `max`, 뷰포트 가운데 무엇이 바뀐 프레임마다 **많아야 한 번** 그 프레임의 마지막 값으로, 그리고 끌기, 플링, 애니메이션이 끝나면 `settled`를 켠 보고를 한 번 보냅니다. 바뀐 것이 없으면 보내지 않습니다. 이미 그 자리에 있어 아무것도 움직이지 않은 요청에는 보고가 없습니다(브라우저가 같은 `scrollTop`에 `scroll` 이벤트를 내지 않는 것과 같습니다). Host의 `scrollTop` 읽기는 마지막 보고를 돌려줍니다. 보고가 오기 전의 읽기에 무엇을 돌려줄지는 Host가 정하지만, 다음 보고가 언제나 이깁니다.
- **`CodeEditor`와의 관계(FR-38, #544).** `SetScrollOffset`(30)과 `CodeScrolled`(55)는 FR-38의 것으로 그대로 둡니다. `CodeEditor`에서 `SetScrollOffset(n, o)`는 `ScrollTo(n, y_px = o, animate 없음)`과 같은 일이고, 둘은 Renderer의 같은 스크롤 상태 하나를 움직입니다(`[leader, 2026-11-22]`: 들어오는 길은 둘이어도 됩니다. 편집기 핸들의 명령과 스크롤 컨테이너의 명령은 오류를 알리는 곳과 사용자가 끄는 중의 처리가 각자 다르고, 약속하는 것은 같은 자리와 같은 보고입니다). 두 핸들러가 다 붙은 편집기에서는 같은 프레임의 `CodeScrolled.offset_px`와 `ScrollChanged.y_px`가 같습니다.
- **`ScrollState`와의 관계(FR-62).** FR-62의 속성과 `RangeRequested` 와이어 보고는 바뀌지 않습니다. `ui::ScrollState`는 `RangeRequested` 대신 이 항목의 `ScrollChanged`를 읽습니다(FR-62, [leader, 2026-11-21], 이슈 #818). 한 배치에서 같은 노드가 FR-62의 이동 요청과 `ScrollTo`를 둘 다 받으면 배치 순서대로 적용합니다.
- **오류(NFR-7).** 모두 `ProtocolError`로 보고하고 그 레코드만 버리며, 배치의 나머지는 적용되고 프로세스는 죽지 않습니다. 없는 `node_id`는 `TableError.UNKNOWN_NODE`입니다. 스크롤 컨테이너가 아닌 노드(`Box`, `Text` 등)에 온 명령은 새 코드 `TableError.NOT_SCROLLABLE`(19)입니다. 값이 말이 안 되는 레코드는 새 코드 `TableError.INVALID_SCROLL`(20)입니다(17과 18은 FR-79의 `DUPLICATE_IO_REQUEST`와 FR-72의 `DUPLICATE_FILE_CALL`이 먼저 썼습니다): NaN이나 무한대 좌표, 음수 폭이나 높이, 모르는 정렬 값이나 `target_kind`, 모르는 플래그 비트, 두 축 비트가 다 꺼진 `ScrollTo`, Lazy 목록이 아닌 위젯의 `item != 0`이나 `Item`, Lazy 목록의 `Content`, 그 컨테이너의 자손이 아닌 `Node` 대상. `OnScrollChanged`를 스크롤 컨테이너가 아닌 노드에 붙이면 기존 `TableError.UNSUPPORTED_PROPERTY`입니다. 길이가 맞지 않는 레코드는 다른 명령과 같이 `InvalidRecordLength`입니다.
- **Host API.** `runtime::Batch::scroll_to(node_id, ScrollTo { x_px: Option<f64>, y_px: Option<f64>, item: u32, animate: bool })`와 `runtime::Batch::scroll_into_view(node_id, ScrollIntoView { target: ScrollTarget, align_x: ScrollAlign, align_y: ScrollAlign, animate: bool })`가 명령을 배치에 기록하고(`ScrollTarget::{Content(Rect), Node(u32, Rect), Item(u32, Rect)}`), `Mutation::ScrollTo`, `Mutation::ScrollIntoView`, `EventPayload::ScrollChanged`, `PropertyKind::OnScrollChanged`가 스키마에 있습니다. 경계 함수는 늘지 않습니다(PR-2).
- **번호.** 명령 30은 FR-38(#544)의 `SetScrollOffset`, 31은 FR-78의 `ReadClipboard`, 32는 FR-79의 `StorageCall`, 33과 34는 FR-72의 `FileCall`, `ReleaseFileHandle`이므로 35, 36입니다. 이벤트 54, 55는 FR-38(#544)의 `CodeMetrics`, `CodeScrolled`, 56은 FR-78의 `ClipboardText`, 57과 59는 FR-79의 `IoAnswer`, `StorageLocation`, 58은 FR-72의 `FileHandles`이므로 60입니다. 속성 178-184는 FR-38(#544)의 편집기 모양과 핸들러, 185는 FR-21(#526)의 `CompactNavigation`이므로 186입니다. 위젯 하나의 블록이 아니라 여러 위젯이 함께 쓰는 핸들러 하나이므로 15.2.2의 십 단위 블록을 열지 않고 마지막 사용분 바로 뒤를 씁니다. 스키마 서술 문자열 끝에 더하므로(`commands=...,ScrollTo,ScrollIntoView`, `events=...,ScrollChanged`, `properties=...,on_scroll_changed`) **스키마 해시가 바뀝니다**. 다른 항목이 먼저 병합되면 번호는 그대로 두고 서술 문자열의 순서만 태그 순서에 맞춥니다.
- **구현 범위.** 스키마와 codegen, Rust 인코더와 디코더, 데스크톱 Kotlin 렌더러(macOS, Windows, Linux가 같은 코드)와 `android-kotlin/shared`의 `NodeTable`, 프로토콜 벡터입니다. dioxus-compose의 HTML 연결(`scrollIntoView`, `scrollTop`/`scrollLeft`, `onscroll`)은 dioxus-compose#200과 #179가 이 와이어 위에 만듭니다.
- **Lazy 목록의 스크롤 상태 (이슈 #1120)** ([leader, 2026-11-29]). `ui` 위젯의 `LazyColumn`도 코드에서 스크롤하고 위치를 읽을 수 있어야 합니다. 대화 기록처럼 맨 끝에서 열리고 새 항목을 따라가는 목록이 그렇습니다. 와이어는 바뀌지 않습니다. 이 항목의 `ScrollTo`, `ScrollChanged`, `OnScrollChanged` 위에 만듭니다.
  - `LazyListState`와 `remember_lazy_list_state()`를 둡니다. `LazyColumn`, `LazyRow`, `LazyGrid`는 `state: Option<LazyListState>`를 받습니다(기본값 `None`). 상태가 없으면 와이어에 새로 실리는 것이 없습니다.
  - 명령: `scroll_to_item(index, offset_dp)`와 `animate_scroll_to_item(index, offset_dp)`는 이 항목의 `ScrollTo`를 `item = index`로, 목록의 주축으로 보냅니다.
  - 읽기(관찰 가능한 상태이며 `ScrollChanged`에서 옵니다): `first_visible_item() -> usize`, `first_visible_item_offset() -> f32`(dp), `can_scroll_forward() -> bool`(거짓이면 끝이 보이는 것입니다), `can_scroll_backward()`, `viewport_size()`.
  - 새 항목을 따라가는 일은 앱의 몫입니다. 새 항목이 오면 `if !s.can_scroll_forward() { s.scroll_to_item(last, 0.0) }`입니다. 위로 스크롤해 둔 독자는 그 자리에 머뭅니다.

수용 기준.
1. `ScrollTo`와 `ScrollIntoView`가 `mutations.bin`에, `ScrollChanged`가 `events.bin`에 레코드로 더해지고(`vectors.json`의 `recordCount`와 이벤트 목록이 늘어남), Rust와 Kotlin이 같은 바이트로 왕복합니다(시험 이름 fr80_scroll_records_round_trip_through_the_protocol_vectors).
2. 내용 1000px, 뷰포트 300px인 `ScrollColumn`에 `ScrollTo(y = 5000)`을 보내면 `ScrollChanged`의 `y_px`가 700이고, `ScrollTo(y = -10)`이면 0입니다. `max_y_px`는 700, `viewport_height_px`는 300입니다(시험 이름 fr80_scroll_to_clamps_to_the_range_and_reports_it).
3. 두 축으로 스크롤하는 `CodeEditor`에서 y 비트만 켠 `ScrollTo`는 x를 그대로 둡니다(시험 이름 fr80_scroll_to_moves_only_the_axes_it_names).
4. 컨테이너를 만든 배치에 함께 온 `ScrollTo(y = 400)`은 처음 측정 뒤에 적용되고, 처음 보고의 `y_px`가 400입니다(시험 이름 fr80_scroll_to_in_the_creating_batch_applies_after_first_layout).
5. `animate`인 `ScrollTo`는 움직이는 동안 프레임마다 많아야 한 번 보고하고, 마지막 보고 하나만 `settled`이며 그 값이 목표입니다(시험 이름 fr80_animated_scroll_reports_once_per_frame_then_settles).
6. 뷰포트 300px인 `ScrollColumn`에서 `Content` 사각형 y=600, h=40에 `Start`는 600, `Center`는 470, `End`는 340, 오프셋 0에서 `Nearest`는 340으로 옮깁니다. 이미 다 보이는 사각형의 `Nearest`는 움직이지 않고 보고도 없습니다(시험 이름 fr80_scroll_into_view_aligns_start_center_end_and_nearest).
7. `Node` 대상은 그 자손 노드 전체를 보이게 합니다(시험 이름 fr80_scroll_into_view_brings_a_descendant_node_into_view).
8. 항목 1000개인 `LazyColumn`에서 `Item(500)`의 `Start`는 보고의 `item`을 500, 주축 오프셋을 0으로 만들고 주축 `max`는 -1.0입니다(시험 이름 fr80_lazy_list_scroll_into_view_reaches_an_unseen_item).
9. `OnScrollChanged`가 없는 노드는 스크롤해도 아무 이벤트도 보내지 않고, 아무도 붙이지 않은 트리의 배치 바이트는 이 항목 전과 같습니다(시험 이름 fr80_only_nodes_with_a_handler_report).
10. 한 프레임에 세 번 움직이는 끌기를 열 프레임 이어 가면 보고는 많아야 열 개이고 각 보고는 그 프레임의 마지막 값입니다(시험 이름 fr80_report_is_at_most_once_per_frame).
11. 사용자가 끄는 동안 온 `ScrollTo`는 무시되고, 보고는 끌기가 만든 위치를 알립니다(시험 이름 fr80_request_during_a_drag_is_ignored).
12. 밀도가 2.0에서 1.0으로 바뀌면 내용의 같은 자리를 유지한 채 픽셀 값이 반인 보고가 한 번 옵니다(시험 이름 fr80_density_change_keeps_the_position_and_reports_new_pixels).
13. `CodeEditor`에서 `SetScrollOffset(o)`와 `ScrollTo(y = o)`는 같은 자리로 옮기고, 같은 프레임의 `CodeScrolled.offset_px`와 `ScrollChanged.y_px`가 같습니다(시험 이름 fr80_code_editor_set_scroll_offset_and_scroll_to_agree).
14. 없는 노드는 `UNKNOWN_NODE`, `Box`에 온 명령은 `NOT_SCROLLABLE`, 위 목록의 잘못된 값은 저마다 `INVALID_SCROLL`로 보고되고, 같은 배치의 나머지 레코드는 적용되며 프로세스는 계속 돕니다(시험 이름 fr80_unknown_node_is_a_protocol_error, fr80_non_scroll_node_is_a_protocol_error, fr80_invalid_scroll_values_are_protocol_errors).
15. Host 디코더는 `ScrollChanged`의 여덟 칸을 그대로 읽고, 모르는 플래그 비트나 72바이트가 아닌 길이를 `ProtocolError`로 돌립니다(시험 이름 fr80_scroll_changed_decodes_every_field).
16. 상태를 붙인 항목 10 000개의 `LazyColumn`에서 `scroll_to_item(9999)` 뒤에 `can_scroll_forward()`가 거짓이고 처음 보이는 항목이 9990보다 크며, Host는 FR-8의 창만 구성합니다(시험 이름 fr80_lazy_list_state_scrolls_to_the_end_and_composes_only_the_window).
17. 같은 항목으로 `scroll_to_item`을 두 번 하면 레코드가 두 개 갑니다(시험 이름 fr80_lazy_list_state_repeats_a_scroll_to_the_same_item).

### FR-80.1 겹친 스크롤과 가장자리 너머의 당김 (`Agreed`, 이슈 #1116, [leader, 2026-12-03])

요청한 쪽: Ember FR-L39(darkpyonix-ember#1179). 홈 화면을 맨 위에서 더 끌어내리면 대시보드가 쏟아져 나오고, 짧게 당기면 되돌아갑니다. 지금은 스크롤 컨테이너가 "시작 가장자리 너머로 끌렸다"를 조상에게 알릴 방법이 없고, 조상이 자식보다 먼저 또는 나중에 스크롤 이동량을 가져갈 방법도 없습니다. Compose는 이것을 `NestedScrollConnection`(`onPreScroll`, `onPostScroll`, `onPreFling`, `onPostFling`)으로 풀고, 가장자리 너머의 남은 이동량이 오버스크롤입니다. 이 항목은 그 모델을 와이어에 그대로 옮깁니다.

**FR-80과의 관계.** FR-80은 위치의 명령과 보고이고 같은 프레임 안의 왕복이 없습니다. 이 항목은 다릅니다. 이동량 하나를 누가 가져가는지는 그 이동량을 적용하기 **전에** 정해져야 하므로, Host의 답이 같은 호출 안에서 돌아와야 합니다. PR-1대로 동기 직접 호출이고, FR-12와 FR-46.5의 소비처럼 핸들러의 반환값이 답입니다. 큐, 스레드 이동, 다음 프레임으로 미루는 답이 없습니다. FR-80의 `ScrollChanged`는 그대로이고, 이 항목의 이벤트는 그것을 대신하지 않습니다.

#### 80.1.1 듣는 쪽

- 핸들러 속성 `OnNestedScroll`을 가진 노드가 듣습니다. **받는 위젯은 이 목록 하나입니다**: `ui`의 컨테이너(`container!`가 만드는 `Column`, `Row`, `Box`, `Card`, `Surface`, `ScrollColumn`, `ScrollRow`, `SelectionContainer`, `Spacer`. `OnPointer`를 받는 컨테이너와 같습니다)와 `LazyColumn`, `LazyRow`, `LazyGrid`, `CodeEditor`. 이 항목의 다른 곳은 이 목록을 "80.1.1의 위젯"이라고 부릅니다. 그 밖의 위젯에 붙이면 기존 `TableError.UNSUPPORTED_PROPERTY`입니다.
- 받을 단계는 비트마스크 속성 `NestedScrollKinds`(`u32`)로 고릅니다. `OnPointer`와 `PointerKinds`(FR-46.1)와 같은 짝입니다. 둘 중 하나라도 없거나 마스크가 0이면 구독이 아닙니다.
- **듣는 범위는 그 노드 안에서 일어나는 스크롤입니다.** 노드 자신이 스크롤 컨테이너면 자기 스크롤도 듣습니다. Renderer는 그 노드의 `Modifier.nestedScroll`을 노드의 스크롤 수정자보다 바깥에 놓기 때문입니다. 그래서 Ember는 홈의 `ScrollColumn` 자체에 핸들러를 붙여 자기 위 가장자리 너머의 당김을 들을 수 있습니다.
- **구독하지 않은 노드에는 수정자가 하나도 붙지 않습니다.** 구독한 노드가 하나도 없는 트리는 수정자 사슬도 와이어도 이 항목 전과 같습니다(NFR-9).
- 이동량을 내는 쪽은 `ScrollColumn`, `ScrollRow`, `LazyColumn`, `LazyRow`, `LazyGrid`, `CodeEditor`(세로 스크롤과, 줄바꿈을 끈 경우의 가로 스크롤), 그리고 Renderer가 그리는 내부 스크롤(시트의 내용, 내비게이션 서랍)입니다. 모두 Compose의 스크롤 가능한 것이므로 Compose가 내는 것을 그대로 전합니다. `CodeEditor`도 자기 스크롤을 Compose의 `scrollable`로 움직이므로 같은 사슬에 들어갑니다.

#### 80.1.2 단계와 순서

Compose의 순서를 그대로 따릅니다.

| 단계 | Compose | 뜻 | 답 |
|---|---|---|---|
| `PreScroll = 1` | `onPreScroll(available, source)` | 자식이 스크롤하기 전, 이동량 전부 | 가져간 이동량 |
| `PostScroll = 2` | `onPostScroll(consumed, available, source)` | 자식이 가져가고 남은 이동량. **가장자리 너머의 당김(오버스크롤)이 이것입니다** | 가져간 이동량 |
| `PreFling = 3` | `onPreFling(available)` | 손을 뗀 순간의 속도, 자식이 플링하기 전 | 가져간 속도 |
| `PostFling = 4` | `onPostFling(consumed, available)` | 자식의 플링이 끝나고 남은 속도 | 가져간 속도 |
| `Settled = 5` | (없음) | 이 사슬로 이동량을 내던 제스처와 그 플링이 끝났습니다 | 읽지 않음 |

- `PreScroll`과 `PreFling`은 가장 바깥 구독 노드부터 안쪽으로, `PostScroll`과 `PostFling`은 가장 안쪽부터 바깥으로 갑니다(Compose의 `NestedScrollDispatcher`와 같습니다). 각 노드는 앞 노드가 가져가고 남은 것을 받습니다.
- `PostScroll`은 플랫폼의 오버스크롤 효과(Android의 늘어남, iOS의 튕김)보다 먼저 옵니다. Compose가 효과에 남은 이동량을 넘기기 전에 사슬을 먼저 부르기 때문입니다. Host가 다 가져가면 효과는 아무것도 받지 않으므로, 당기는 동안 늘어남이나 튕김이 보이지 않습니다. 가져가지 않으면 지금처럼 효과가 보입니다.
- **`Settled`가 오는 때.** 출처마다 입력이 끝났다고 말하는 신호에서 옵니다. 시간 제한으로 만들지 않습니다.
  - 터치, 펜: 손을 떼면 Compose가 `PreFling`과 `PostFling`을 부르고, `PostFling` 바로 뒤에 한 번.
  - 트랙패드(macOS, Windows): 창이 손가락을 뗐다고 알리면(80.1.5) Compose가 같은 흐름으로 플링하고, `PostFling` 바로 뒤에 한 번. Linux X11의 트랙패드는 휠이므로 마우스 휠의 규칙을 따릅니다.
  - 마우스 휠: 휠에는 손을 떼는 순간이 없습니다. Compose의 휠 스크롤이 그 휠 이어짐을 멈췄다고 판정하는 때(Compose 자신의 판정, 80.1.5)에 한 번.
- 쥐고 있던 포인터 레코드(FR-46.4의 `Move`)가 있으면 그것을 먼저 내보내고 보냅니다. 46.4와 같은 규칙으로 순서가 바뀌지 않게 합니다. 이 이벤트 자신은 합치지 않습니다. 답이 그 이동량에 대한 것이어야 하기 때문입니다.

#### 80.1.3 이벤트 레코드 `NestedScroll` (이벤트 태그와 페이로드 형식 번호는 스키마 차례에 정합니다)

공통 머리 16바이트(`node_id`, `handler_id`) 뒤에 페이로드가 옵니다. 44바이트 고정이고 가변 부분이 없습니다(PR-4).

| 오프셋 | 칸 | 뜻 |
|---|---|---|
| 16 | `phase: u32` | 위 표. 모르는 값은 Host에서 `ProtocolError` |
| 20 | `source: u32` | `Drag = 1`(손가락, 펜, 트랙패드가 끄는 동안), `Wheel = 2`(마우스 휠), `Fling = 3`(손을 뗀 뒤의 플링이 내는 이동량). 모르는 값은 `ProtocolError` |
| 24 | `pointer_type: u32` | 그 이동량을 만든 입력. `None = 0`(포인터가 아닌 입력: 키보드, 접근성 동작), `Mouse = 1`, `Touch = 2`, `Pen = 3`, `Trackpad = 4`. 앞의 넷은 FR-46 `Pointer.pointer_type`과 같은 숫자입니다. 플링 단계와 `Settled`는 그 제스처를 시작한 입력의 값입니다. 모르는 값은 `ProtocolError` |
| 28 | `available_x: f32` | 스크롤 단계에서는 이 노드에 남은 이동량(물리 픽셀), 플링 단계에서는 속도(물리 픽셀/초) |
| 32 | `available_y: f32` | 위와 같음 |
| 36 | `consumed_x: f32` | `PostScroll`, `PostFling`만: 안쪽(자식과 더 안쪽 구독 노드)이 이미 가져간 양. 그 밖의 단계는 0 |
| 40 | `consumed_y: f32` | 위와 같음 |

- **단위는 물리 픽셀입니다.** FR-80과 같은 단위이고, Compose가 넘기는 그대로라 Renderer가 나누고 Host가 다시 곱하면서 어긋나는 일이 없습니다. Host API가 dp로 바꾸는 도우미를 줍니다(80.1.6). 칸이 `f64`가 아니라 `f32`인 것은 Compose의 `Offset`과 `Velocity`가 `f32`이고, 답을 `i64` 하나에 두 칸으로 싣기 때문입니다(80.1.4).
- **부호는 Compose의 것입니다.** 내용이 아래(오른쪽)로 움직이는 쪽이 양수입니다. 손가락을 아래로 끌면 `available_y`가 양수이고, 맨 위에서 더 끌어내리면 `PostScroll`의 `available_y`가 양수로 남습니다. 휠도 같은 규약으로 바꿔 보냅니다. FR-46의 `Pointer.delta_y`는 양수가 아래로 스크롤(내용은 위로)이므로 부호가 반대이며, 그것은 바뀌지 않습니다.
- **`pointer_type`을 정하는 곳.** Compose의 nested scroll 콜백은 입력의 종류를 넘기지 않습니다. Renderer는 이동량을 낸 컨테이너가 그 직전에 받은 포인터 사건으로 정합니다: 누름의 포인터 종류(터치, 펜, 마우스), 휠(`Mouse`), 트랙패드의 팬(`Trackpad`, macOS와 Windows, 80.1.5). Linux X11의 트랙패드는 휠이므로 `Mouse`입니다. 포인터 사건 없이 움직인 스크롤은 `None`입니다.
- `Settled`의 네 수치 칸은 0입니다. `source`와 `pointer_type`은 그 제스처의 것입니다.

#### 80.1.4 답: 동기 반환값 하나

- 핸들러는 가져간 양을 소비 표시로 남기고, 경계가 그 값을 `dispatch_event`의 `i64` 결과(`MutationBatch.result`)로 돌려줍니다. FR-12와 같은 길이고 경계 진입점은 늘지 않습니다(PR-2).
- **인코딩: `f32` 둘이 `i64` 하나를 나눕니다.** 낮은 32비트가 x, 높은 32비트가 y의 IEEE 754 비트입니다. 스키마가 이미 `f32` 둘을 `u64` 하나에 싣는 방식(낮은 32비트가 첫 값)과 같습니다. 0은 아무것도 가져가지 않은 것이므로, 언제나 0을 돌려주는 Host는 지금처럼 아무것도 가져가지 않습니다.
- Renderer는 답을 축마다 `available`과 같은 방향의 `[0, |available|]`로 자릅니다. NaN은 0입니다. 더 많이, 또는 반대 방향으로 가져간다는 답은 오류가 아니라 잘립니다(FR-80의 `ScrollTo`가 범위 밖 값을 자르는 것과 같습니다). `Settled`의 답은 읽지 않습니다.
- Renderer의 `EventDispatcher`는 지금 결과를 `result != 0L`로만 읽습니다. 이 이벤트에는 결과 전체를 돌려주는 길을 둡니다(Kotlin 안의 일이고 경계는 그대로입니다).
- 같은 호출의 배치는 지금처럼 그 자리에서 적용됩니다. 그래서 Host가 당김 거리를 상태로 들고 그 상태로 덮개의 오프셋을 바꾸면, 그 변경이 같은 프레임에 그려집니다.
- FR-12의 Host 규칙이 그대로입니다. 핸들러 안에서 Renderer를 동기로 부르지 않습니다.

#### 80.1.5 휠과 트랙패드

**마우스 휠.**
- Compose는 가장자리에서 더 갈 수 없는 휠을 스크롤 가능한 것이 소비하지 않고, 그 휠은 nested scroll로도 가지 않습니다. 그래서 마우스 휠로는 가장자리 너머의 당김이 지금 아무 데도 닿지 않습니다.
- Renderer가 그 자리를 채웁니다. 위에 `OnNestedScroll` 구독 노드가 있는 스크롤 컨테이너에서(그런 구독이 없으면 아무것도 붙지 않습니다) 컨테이너가 소비하지 않은 휠이 그 축의 가장자리에 막힌 것이면, 그 휠을 물리 픽셀 이동량으로 바꿔 `source = Wheel`, `pointer_type = Mouse`의 `PreScroll`과 `PostScroll`로 사슬에 보냅니다. 자식이 가져간 양은 0입니다. 어느 구독 노드든 일부라도 가져가면 그 휠은 Compose에도 소비된 것으로 표시되어 더 바깥의 스크롤 컨테이너가 움직이지 않습니다.
- **환산은 Compose의 것만 씁니다.** 휠 한 칸이 몇 픽셀인지는 같은 휠이 그 컨테이너 안을 움직이는 거리와 같아야 하고, 그 값은 Compose의 플랫폼 스크롤 설정이 플랫폼마다(Windows는 컨테이너 크기에 따라) 정합니다. 그 설정은 지금 Compose 안에 닫혀 있으므로 포크가 공개합니다(포크 이슈 "wheel step to pixels"). **가장자리 휠의 `PostScroll`은 그 공개를 담은 포크 커밋으로 `renderer/scripts/build-compose.sh`의 고정 커밋을 옮기는 변경과 함께 들어옵니다.** 그 전에 Renderer가 자기 환산으로 대신 보내지 않습니다.
- 마우스 휠의 `Settled`도 같은 포크 공개분에서 옵니다. Compose의 휠 스크롤이 한 이어짐을 멈췄다고 보는 판정을 Renderer가 그대로 읽고, 따로 시간을 재지 않습니다.

**트랙패드.**
- 트랙패드의 두 손가락 스크롤은 휠이 아니라 팬 제스처입니다. 포크의 창은 OS가 손가락의 상태를 알려 주는 곳에서 손가락이 닿아 있는 동안을 Compose의 `PanStart`, `PanMove`, `PanEnd`로 보내고, 손가락을 뗀 순간이 `PanEnd`입니다(포크 이슈 "trackpad scroll phases"). OS가 알려 주는 곳은 macOS(`NSEvent`의 `phase`와 `momentumPhase`)와 Windows(DirectManipulation)입니다. 손가락을 뗀 뒤 OS가 보내는 관성 이동은 Compose에 넘기지 않고 버립니다. 관성은 Compose가 `PanEnd`의 속도로 시작하는 플링이 맡습니다. 그래야 관성 이동이 "더 당김"으로 읽히지 않고, 터치와 같은 `PreFling`, `PostFling`, `Settled` 흐름이 됩니다.
- **Linux X11의 한계.** X11에는 트랙패드의 손가락 뗌을 알리는 표지가 없습니다. XI2의 부드러운 스크롤에는 끝 표지가 없고, libinput의 스크롤 멈춤은 xf86-input-libinput이 넘기지 않으며, XI 2.4의 제스처는 핀치와 스와이프만 다룹니다. 그래서 X11에서는 트랙패드가 계속 휠입니다. 창은 그것을 `PanStart`, `PanEnd` 없이 휠 이동량으로 보내고, 이 항목은 그것을 마우스 휠과 같게 다룹니다(`source = Wheel`, `pointer_type = Mouse`, 마우스 휠의 `Settled` 규칙). 손가락 뗌을 침묵으로 짐작하는 시간 제한은 두지 않습니다. [leader, 2026-12-03]
- Wayland 창은 포크의 별도 이슈이고 이 항목에 들어 있지 않습니다. 그 창이 생기면 같은 `PanStart`, `PanMove`, `PanEnd`를 쓰므로 이 항목의 Renderer는 바뀌지 않습니다.
- Compose의 트랙패드 스크롤은 가장자리에서도 이동량을 nested scroll로 보내므로, 트랙패드의 가장자리 너머 당김은 Renderer가 따로 채우지 않아도 `PostScroll`(`source = Drag`, `pointer_type = Trackpad`)로 옵니다. macOS와 Windows에서 그렇습니다.
- **이 동작도 그 포크 커밋으로 고정 커밋을 옮기는 변경과 함께 들어옵니다.** 그 전의 창은 트랙패드를 휠로 보내며, Renderer는 그것을 트랙패드로 추측하지 않습니다.
- Android의 트랙패드는 Compose가 이미 팬으로 받으므로 같은 흐름입니다. iOS는 이 항목에서 바뀌는 것이 없습니다.

#### 80.1.6 Host API

- 80.1.1의 위젯이 `on_nested_scroll: Option<(NestedScrollKinds, impl FnMut(NestedScroll) + 'static)>`를 받습니다(기본값 `None`). `on_pointer`와 같은 모양입니다. `CodeEditor`는 `ui` 함수가 없으므로 `rsx!`의 `onnestedscroll`과 `nested_scroll_kinds`로 받습니다.
- `NestedScrollKinds`는 `PointerKinds`와 같은 비트 묶음입니다: `PRE_SCROLL`, `POST_SCROLL`, `PRE_FLING`, `POST_FLING`, `SETTLED`, 그리고 `FLING_SCROLL`(이것이 없으면 `source = Fling`인 `PreScroll`, `PostScroll`은 보내지 않습니다. 플링 동안 프레임마다 가는 이벤트를 원하지 않는 Host의 비용을 없앱니다).
- 핸들러가 받는 `NestedScroll`:
  - `phase() -> NestedScrollPhase`, `source() -> NestedScrollSource`, `pointer_type() -> NestedScrollPointer`
  - `available() -> (f32, f32)`, `consumed_by_children() -> (f32, f32)`(물리 픽셀, 플링 단계는 픽셀/초)
  - `available_dp() -> (f32, f32)`: FR-80의 `scroll_px_to_layout_dp`와 같은 밀도와 확대로 나누되 부호를 지킵니다
  - `consume(x: f32, y: f32)`, `consume_dp(x: f32, y: f32)`, `consume_all()`
- `rsx!` 경로: `writer::event_property`에 `"nestedscroll" | "onnestedscroll"`를 `OnNestedScroll`로, 속성 `nested_scroll_kinds`를 `NestedScrollKinds`로 매핑합니다.
- 스키마: `EventPayload::NestedScroll { phase, source, pointer_type, available_x, available_y, consumed_x, consumed_y }`, `PropertyKind::OnNestedScroll`, `PropertyKind::NestedScrollKinds`, 열거형 `NestedScrollPhase`, `NestedScrollSource`, `NestedScrollPointer`. 경계 함수는 늘지 않습니다.

Ember의 당겨서 열기는 이렇게 씁니다(설명용).

```rust
ScrollColumn(
    modifier = Modifier::new().fill_max_size(),
    on_nested_scroll = Some((
        NestedScrollKinds::PRE_SCROLL | NestedScrollKinds::POST_SCROLL | NestedScrollKinds::SETTLED,
        move |event: NestedScroll| match event.phase() {
            // 열리던 중이면 위로 미는 손가락이 내용보다 먼저 덮개를 닫습니다.
            NestedScrollPhase::PreScroll if pull.get() > 0.0 => {
                let (_, dy) = event.available_dp();
                let taken = dy.max(-pull.get());
                pull.set(pull.get() + taken);
                event.consume_dp(0.0, taken);
            }
            // 맨 위 너머로 끌어내린 만큼이 당김입니다.
            NestedScrollPhase::PostScroll => {
                let (_, dy) = event.available_dp();
                if dy > 0.0 {
                    pull.set(pull.get() + dy);
                    event.consume_dp(0.0, dy);
                }
            }
            NestedScrollPhase::Settled => settle(pull.get()), // 열거나 되돌리고, 덮개는 렌더러가 재생합니다
            _ => {}
        },
    )),
) { /* ... */ }
```

#### 80.1.7 오류(NFR-7)

모두 `ProtocolError`이고 그 레코드만 버리며 프로세스는 계속 돕니다. Host 디코더: 모르는 `phase`, `source`, `pointer_type`, 44바이트가 아닌 길이. Renderer: 지원하지 않는 위젯의 `OnNestedScroll`과 `NestedScrollKinds`는 `UNSUPPORTED_PROPERTY`. 답이 범위 밖인 것은 오류가 아닙니다(80.1.4).

#### 80.1.8 번호

이벤트 하나(`NestedScroll`), 페이로드 형식 하나, 핸들러 속성 하나(`OnNestedScroll`), 값 속성 하나(`NestedScrollKinds`), 열거형 셋. 번호는 스키마 차례가 다음 빈 번호로 정하고, 서술 문자열 끝에 더하므로 스키마 해시가 바뀝니다. FR-18.1이 예약해 두고 아무도 쓰지 않은 이벤트 15(`Scroll`)와 속성 74(`OnScroll`)는 전송된 적이 없으므로, 스키마 차례가 FR-46이 67과 8을 다시 쓴 것과 같이 이 둘을 쓸 수 있습니다.

#### 80.1.9 비용

- 구독하지 않은 트리: 0. 수정자도, 레코드도 늘지 않습니다.
- 구독한 노드 하나: 끌기나 휠 이동량 하나에 `PreScroll`, `PostScroll` 가운데 마스크가 고른 것만큼 동기 호출이 갑니다. 손가락과 트랙패드 입력은 프레임보다 자주 오므로 프레임당 여러 번일 수 있습니다. 합칠 수 없는 것은 답이 그 이동량에 대한 것이어야 하기 때문입니다. 필요한 단계만 고르게 한 것이 이 비용의 손잡이이고, 그 상한과 실제 값은 수용 기준 16이 잽니다.

#### 80.1.10 구현 범위

스키마와 codegen, Rust 인코더와 디코더, `ui` API와 `writer`, 공유 Kotlin 인터프리터(데스크톱 세 OS, iOS가 같은 파일, Android는 `android-kotlin/shared`의 사본), `CodeEditor`의 두 편집기 표면, 프로토콜 벡터, Android 계측 또는 Robolectric 테스트. 휠 한 칸의 픽셀 값과 그 멈춤 판정, 그리고 macOS와 Windows 트랙패드의 팬과 손가락 뗌은 포크에서 오고(80.1.5), 고정 커밋을 옮기는 변경과 함께 들어옵니다. Web은 같은 인터프리터이고, 브라우저의 휠과 터치가 같은 Compose 경로를 탑니다.

#### 80.1.11 수용 기준

1. `NestedScroll`, `OnNestedScroll`, `NestedScrollKinds`가 Rust와 Kotlin에서 같은 바이트로 왕복하고, 기존 벡터의 바이트는 바뀌지 않습니다. 모르는 `phase`, `source`, `pointer_type`, 44바이트가 아닌 길이는 `ProtocolError`입니다(`fr80_nested_scroll_records_round_trip_through_the_protocol_vectors`, `fr80_nested_scroll_decoder_rejects_unknown_values`).
2. 답의 인코딩: 핸들러가 `consume(3.5, -12.0)`을 남기면 `dispatch_event`의 결과가 낮은 32비트에 3.5, 높은 32비트에 -12.0의 비트를 싣고, 아무것도 남기지 않으면 0입니다(`fr80_nested_scroll_answer_is_two_f32_in_the_result`).
3. 오프셋 0인 `ScrollColumn`에 핸들러를 달고 터치로 120px 끌어내리면 `PostScroll`이 `source = Drag`, `pointer_type = Touch`로 오고, 그 `available_y`의 합이 터치 슬롭을 뺀 끌기 거리와 같으며 양수입니다. 내용은 움직이지 않습니다(`fr80_post_scroll_reports_the_pull_past_the_start_edge`).
4. 맨 끝까지 스크롤한 `ScrollColumn`을 위로 더 밀면 `PostScroll`의 `available_y`가 음수로 옵니다. `ScrollRow`에서는 같은 일이 x로 일어납니다(`fr80_post_scroll_reports_the_push_past_the_end_edge`, `fr80_post_scroll_reports_on_the_cross_axis_container`).
5. 바깥 `Box`가 `PreScroll`을 다 가져가면 안쪽 `ScrollColumn`은 움직이지 않고 `ScrollChanged`도 오지 않습니다. 절반만 가져가면 안쪽은 나머지 절반만큼 움직입니다(`fr80_pre_scroll_consumed_by_an_ancestor_does_not_scroll_the_child`, `fr80_partial_consumption_passes_the_rest_on`).
6. 바깥과 안쪽에 구독 노드가 둘 있으면 `PreScroll`은 바깥이, `PostScroll`은 안쪽이 먼저 받고, 각자 앞의 것이 남긴 것을 받습니다(`fr80_pre_goes_outermost_first_post_goes_innermost_first`).
7. 핸들러를 단 스크롤 컨테이너는 자기 스크롤의 `PreScroll`과 `PostScroll`을 받습니다. 바깥 `Box`의 구독 노드가 그 안의 `CodeEditor`를 맨 위 너머로 끈 것을 `PostScroll`로 받습니다(`fr80_handler_on_the_container_hears_its_own_scroll`, `fr80_code_editor_scroll_feeds_the_chain`).
8. 답이 `available`보다 크거나, 방향이 반대이거나, NaN이면 잘리고 오류가 없습니다(`fr80_answer_is_clamped_to_what_was_available`).
9. 손을 떼면 `PreFling`, `PostFling`, `Settled`가 이 순서로 한 번씩 옵니다. `PreFling`에서 속도를 다 가져가면 자식은 플링하지 않습니다. 마스크에 `FLING_SCROLL`이 없으면 플링 중의 `PreScroll`, `PostScroll`은 오지 않습니다(`fr80_release_sends_pre_fling_post_fling_then_settled`, `fr80_kinds_mask_limits_what_is_sent`).
10. `PostScroll`을 다 가져가면 플랫폼 오버스크롤 효과가 아무 이동량도 받지 않고, 가져가지 않으면 받습니다(테스트용 `OverscrollEffect`로 확인, `fr80_consumed_post_scroll_leaves_nothing_for_the_overscroll_effect`).
11. 데스크톱 마우스 휠(포크 공개분이 든 고정 커밋에서): 오프셋 0인 `ScrollColumn` 위에서 휠을 위로 굴리면 `PostScroll`이 `source = Wheel`, `pointer_type = Mouse`, 양수 `available_y`로 오고, 그 값이 같은 휠 한 칸이 그 컨테이너 안을 움직이는 픽셀과 같습니다. 핸들러가 가져가면 더 바깥의 `ScrollColumn`이 움직이지 않습니다. Compose가 그 휠 이어짐을 멈췄다고 판정하면 `Settled`가 한 번 옵니다(`fr80_wheel_past_the_edge_is_reported_as_post_scroll`, `fr80_wheel_step_matches_the_containers_own_scroll`, `fr80_wheel_settles_when_compose_ends_the_wheel_scroll`).
12. 트랙패드(macOS와 Windows용. 포크의 팬이 든 고정 커밋에서, 렌더러 테스트는 장면에 `PanStart`, `PanMove`, `PanEnd`를 보냅니다): 맨 위에서 두 손가락으로 끌어내리면 `PostScroll`이 `source = Drag`, `pointer_type = Trackpad`로 오고, `PanEnd` 뒤에 `PreFling`, `PostFling`, `Settled`가 한 번씩 옵니다. `PanEnd` 뒤에는 `source = Fling`이 아닌 이동량이 오지 않습니다. Linux X11는 트랙패드가 휠이라는 것만 확인합니다: 창이 보낸 휠 이동량(`PanStart`, `PanEnd` 없음)이 마우스 휠과 같이 `source = Wheel`, `pointer_type = Mouse`로 오고 `Settled`는 마우스 휠의 규칙으로 한 번 옵니다(`fr80_linux_x11_trackpad_behaves_as_a_wheel`, `fr80_trackpad_pull_past_the_edge_is_post_scroll`, `fr80_trackpad_release_flings_and_settles`).
    - **Android의 마우스 휠도 11과 같게 동작합니다.** Android의 Compose는 포크가 아니므로 휠 환산과 멈춤 판정을 포크에서 읽을 수 없습니다. 그래서 Renderer가 같은 규칙을 직접 씁니다. 휠 한 칸의 픽셀은 플랫폼 값인 `ViewConfiguration.getScaledVerticalScrollFactor()`와 `getScaledHorizontalScrollFactor()`(Android API 26, `android.view.ViewConfiguration`)이고, Android의 Compose가 같은 휠로 컨테이너를 움직이는 거리도 이 값입니다(`AndroidScrollable.android.kt`의 `AndroidConfig`). 휠 이어짐의 끝은 포크의 Compose 규칙과 같습니다: 마지막 이동량을 적용한 뒤 50 ms 동안 다음 휠이 오지 않으면 멈춥니다. 부드러운 스크롤의 애니메이션이 `d` ms이면 그 끝에서 `50 − d` ms를 기다리고, 0.5 px보다 작은 이동량은 이어짐을 시작하지 않거나 끝냅니다(포크 `MouseWheelScrollingLogic.kt`의 `dispatchMouseWheelScroll`과 `ScrollProgressTimeout = 50L`, `extended/compose/docs/mouse-wheel-scroll.md`의 "The stop rule, exactly", 포크 #377 `e713ab8e5d9`). 애니메이션 중에는 프레임마다 새로 온 휠을 목표에 더하고, 한 프레임의 이동량을 컨테이너가 다 가져가지 못하면(가장자리에 닿으면) 애니메이션을 끝냅니다. 이 규칙은 포크와 한 단계씩 같으며 Android와 iOS가 한 벌을 함께 씁니다. 가장자리 너머 휠의 `PostScroll`과 휠의 `Settled`는 데스크톱과 같습니다(`fr80_android_wheel_step_is_the_platform_scroll_factor`, `fr80_android_wheel_settles_after_the_stop_rule`, `fr80_android_wheel_reaching_the_edge_mid_animation_settles_by_the_stop_rule`). [leader, 2026-12-04, 이슈 #1116]
    - **iOS와 iPadOS의 마우스 휠도 같습니다.** iPadOS의 마우스와 트랙패드 휠은 UIKit을 거쳐 Compose에 `Scroll`로 옵니다. iOS의 Compose는 JetBrains의 것이라 포크의 공개분이 없으므로, 휠 한 칸의 픽셀은 JetBrains iOS Compose가 같은 휠로 컨테이너를 움직이는 값인 `scrollDelta × −64 dp`입니다(JetBrains compose-multiplatform-core `v1.13.0-rc01`, `f39822e6`의 `compose/foundation/foundation/src/iosMain/.../gestures/UikitScrollable.ios.kt`, `UiKitScrollConfig`). 휠 이어짐의 끝은 위 Android와 같은 포크 규칙입니다(`fr80_ios_wheel_step_is_the_uikit_scroll_config_unit`). [leader, 2026-12-04, 이슈 #1116]
13. **겹친 당겨서 열기(이슈의 끝 조건).** 렌더러 테스트(가짜 Host, 테스트 시계): 핸들러를 단 `ScrollColumn`을 맨 위에서 터치로 끌어내리는 동안 가짜 Host가 `PostScroll`을 가져가 덮개 노드의 오프셋을 같은 배치로 바꾸면, 그 프레임의 덮개 위치가 당긴 거리와 같고 `ScrollColumn`의 오프셋은 0입니다. 위로 되밀면 `PreScroll`이 덮개를 먼저 닫고 덮개가 닫힌 뒤에야 내용이 움직입니다. 아래로 스크롤하는 끌기는 덮개를 열지 않습니다. 같은 흐름을 트랙패드 팬과 마우스 휠로 한 번씩 더 합니다. Host 쪽 테스트는 같은 사건열을 `dispatch_event`로 넣어 같은 상태와 배치를 확인합니다(`fr80_nested_pull_to_reveal_opens_on_a_pull_past_the_top`, `fr80_nested_pull_to_reveal_closes_before_the_content_scrolls`, `fr80_scrolling_down_never_reveals`).
14. Android: 같은 당겨서 열기가 실제 터치 입력 경로(계측 또는 Robolectric)에서 `PostScroll`로 오고, 가져간 동안 늘어남 효과가 보이지 않습니다(`fr80_android_touch_pull_reaches_post_scroll`). iOS는 시뮬레이터와 기기에서 손으로 확인하고 이 항목에 적습니다. macOS와 Windows의 실제 트랙패드, 세 데스크톱 OS의 터치와 Linux X11 트랙패드의 손맛은 사람이 확인하고 이 항목에 적습니다.
15. 구독하지 않은 노드에는 `nestedScroll` 수정자도 휠 가장자리 처리도 붙지 않고, 아무도 구독하지 않은 트리의 배치 바이트는 이 항목 전과 같습니다. `writer`가 `onnestedscroll`과 `nested_scroll_kinds`를 매핑하고, 80.1.1의 위젯이 `ui`의 `on_nested_scroll`이나 `rsx!`로 두 속성을 씁니다(`fr80_only_subscribed_nodes_get_a_nested_scroll_modifier`, `fr80_writer_maps_on_nested_scroll`, `fr80_ui_containers_take_on_nested_scroll`).
16. **NFR-9 측정.** 구독한 노드가 바깥과 안쪽에 하나씩 있는 화면에서 240Hz 입력의 끌기를 60Hz 프레임으로 이어 가면: 프레임당 `NestedScroll` 호출 수가 그 프레임에 들어온 입력 수 × 마스크가 고른 스크롤 단계 수 × 구독 노드 수(이 배치에서 4 × 2 × 2 = 16) 이하이고, 정상 상태 할당이 Host와 Renderer 모두 0이며, 그 호출들에 쓴 Host 시간의 합이 프레임 시간 예산의 10%(NFR-9) 안입니다. 호출 수, 호출당 p50과 p99, 프레임당 합계를 이 항목에 적습니다(`fr80_nfr9_nested_scroll_calls_per_frame_are_bounded`).

### FR-81 `NativeView`: 플랫폼 뷰를 노드의 사각형에 놓는 자리 (`Agreed`, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md), 이슈 #680, #932)

> **1.0 작업(소유자, 2026-11-21).** macOS 밖의 플랫폼(Windows, Linux, Android, iOS, Web)의 `NativeView`는 1.0에 들어갑니다. 다섯 플랫폼 모두 구현이 들어갔고, 플랫폼별 증거는 수용 기준 아래에 있습니다(이슈 #932).

요청한 쪽은 darkpyonix-ember의 에디터 창입니다(ember INTENT D44, `docs/design/EDITOR-WEBVIEWS.md`, ember #823). 확장의 웹뷰 패널, 커스텀 편집기, 노트북 출력은 창 안의 자기 패널에서 플랫폼 웹뷰로 돕니다. 그러려면 Compose가 그린 창의 한 사각형에 플랫폼 뷰를 놓고, 배치를 따라 옮기고, 자르고, 겹침 순서를 맞추고, 포커스를 주고받는 자리가 필요합니다.

**이 항목은 웹뷰가 아닙니다.** compose-rust는 여기서 뷰를 만들지 않고 새로 링크하는 것도 없습니다. Host나 Host가 쓰는 크레이트가 만든 뷰(NSView, HWND, X11 창, Android `View`)를 받아 놓기만 합니다. 그래서 INTENT C1과 NFR-2는 이 항목으로 바뀌지 않습니다. 웹뷰를 만들어 이 자리에 붙이는 것은 FR-92의 `WebView` 위젯이며, 그 뷰는 Host가 아니라 Renderer가 포크의 웹뷰 호스트로 만듭니다(INTENT C1, 소유자 2026-11-27).

창 쪽의 일은 포크의 `WindowPlatform.nativeViews`가 합니다(포크 PR #207, INTENT D19). 그 인터페이스는 `parentHandle`, `attach(id, handle)`, `setFrame`(픽셀), `setVisibleRegion(clip, holes)`(구멍은 둥근 사각형), `setVisible`, `focus(id)`, `focusScene()`, `detach`, 그리고 창 이벤트 `NATIVE_VIEW_FOCUS_IN`/`OUT`, `POINTER_ENTER`/`EXIT`, `onScaleChanged`입니다. 이 저장소는 그 호출을 부르는 Renderer 쪽 연결과 와이어만 둡니다.

- **새 위젯 `NativeView`(`WidgetKind` 48).** 자식을 받지 않습니다. 자식을 넣으면 `ProtocolError`입니다. 내재 크기는 0이고, 크기는 수정자(`Size`, `FillMax*`, `Weight`)와 부모의 제약으로 정합니다. 배경, 테두리, 모양 수정자는 뷰 밑의 Compose 면에 그려지며, 뷰가 덮지 않은 곳(뷰가 아직 붙지 않았거나 숨었을 때)에서만 보입니다.
- **부모 핸들의 보고: 이벤트 `NativeViewParent`(이벤트 태그 61).** Host는 뷰를 그 창의 부모 핸들에 대고 만듭니다. Renderer는 `NativeView` 노드가 처음 들어온 창에 대해 이 이벤트를 한 번 보냅니다. 핸들이 바뀌거나 창이 닫히면 다시 보내고, 닫힐 때의 핸들은 0입니다. 레코드는 머리 16바이트(노드 id는 그 `Window` 노드, 루트 창이면 루트) 뒤에 `handle: u64@16`, `kind: u16@24`, `reserved: u16@26`, `scale: f32@28`가 오는 32바이트입니다. `kind`는 `AppKit=1`, `Win32=2`, `X11=3`, `Android=4`, `UIKit=5`, `Dom=6`(Web 자리)이고, `scale`은 그 창의 backing scale입니다. scale이 바뀌면 같은 이벤트가 새 값으로 다시 옵니다. `NativeView`가 하나도 없는 트리에서는 이 이벤트가 나오지 않습니다.
- **뷰 붙이기: 명령 `AttachNativeView`(명령 태그 37).** 24바이트 고정 레코드(`tag=37, len=24`)이며 머리 4바이트 뒤에 `node_id: u32@4`, `reserved: u32@8`, `reserved: u32@12`, `handle: u64@16`이 옵니다(`handle`을 8바이트 경계에 맞춥니다). 예약 칸은 0이어야 합니다. Renderer는 그 노드의 창에 `attach(node_id, handle)`를 부르고, 처음에는 숨긴 채 다음 배치 뒤에 자리와 보이는 영역을 정한 다음 보입니다. `handle = 0`은 떼기입니다. 노드를 지워도 떼어집니다. 뷰의 주인은 언제나 Host입니다. Renderer는 뷰를 놓고 뗄 뿐 파괴하지 않습니다. Host는 떼기가 적용된 배치 뒤에 뷰를 파괴합니다. 한 노드에 이미 뷰가 붙어 있으면 새 핸들이 옛 핸들을 대신합니다(옛 것은 떼어짐).
- **자리(Renderer의 것, D5).** Renderer는 노드의 `boundsInWindow`를 물리 픽셀로 `setFrame`에 넘깁니다. 배치, 스크롤, 창 크기, 확대 배율(FR-43)이 바뀔 때마다 보내되, Host와의 왕복은 없습니다. 뷰의 새 자리는 그 자리를 만든 프레임과 같은 프레임에 보여야 합니다. 스크롤하는 동안 뷰가 Compose 내용보다 한 프레임 늦게 따라오지 않아야 합니다(NFR-9의 "입력 지연 프레임 없음"). Host는 노드의 위치를 받지 않습니다.
- **보이는 영역.** `clip`은 조상들의 자르기(스크롤 컨테이너, `Clip` 수정자, 창 가장자리)를 합친 사각형입니다. 노드가 완전히 밖으로 나가면 뷰를 숨깁니다(영역이 비면 `setVisible(false)`와 같습니다). `holes`는 그 노드보다 위에 그려지는 Compose 층이 뷰와 겹치는 곳입니다. 그런 층은 `Popover`(FR-77), 메뉴, 닫힌 선택 필드의 목록(FR-64), 대화상자와 시트, 서랍(FR-21), 툴팁, 일시 메시지입니다. 구멍은 그 층의 모양을 따른 둥근 사각형이고 그림자 범위를 포함합니다. 구멍에서는 뷰가 가려지고 그 밑의 Compose 면이 그린 층이 보이므로, 겹친 층이 뷰 위에 있는 것처럼 보입니다. 층이 열리거나 닫히거나 움직이면 같은 프레임에 영역을 다시 보냅니다. 대화상자의 어두운 막처럼 창 전체를 덮는 막은 구멍 대신 뷰 전체를 가립니다.
- **숨기기: 속성 `NativeVisible`(속성 태그 190, bool, 기본 true).** 거짓이면 뷰를 숨기되 떼지 않으므로, 뷰의 상태(웹 페이지와 그 스크립트 상태)가 남습니다. 참이면 같은 뷰를 다시 보입니다. 노드를 지우는 것은 떼기이고 숨기기가 아닙니다.
- **포커스: 이벤트 `NativeViewFocus`(이벤트 태그 62)와 명령 `FocusNativeView`(명령 태그 38).** 이벤트는 머리 16바이트 뒤에 `focused: u32@16`가 오는 24바이트입니다(나머지는 0). 핸들러 속성 `OnNativeViewFocus`(속성 태그 191)가 붙은 노드만 보냅니다. 뷰 안을 누르면 플랫폼이 그 뷰에 키보드 포커스를 줍니다. 그러면 Renderer는 Compose의 포커스를 거두어(어느 필드에도 캐럿이 남지 않게) `focused=1`을 보냅니다. 명령 `FocusNativeView`는 16바이트 고정 레코드(`tag=38, len=16`)이며 머리 4바이트 뒤에 `node_id: u32@4`, `focus: u32@8`, `reserved: u32@12`(0)가 오고, `focus=1`이면 `focus(id)`, `0`이면 `focusScene()`입니다. 포커스를 가진 뷰가 숨거나 떼어지거나 노드가 지워지면 포커스는 Compose로 돌아가고 `focused=0`이 옵니다. 창이 비활성화되면 `focused=0`, 다시 활성화되어 그 뷰가 다시 포커스를 받으면 `focused=1`입니다. FR-65의 `RequestFocus`가 Compose 노드에 포커스를 주면 뷰는 포커스를 잃고 `focused=0`이 옵니다.
- **입력.** 보이는 영역 안의 포인터, 스크롤, 끌어 놓기, 커서 모양은 뷰의 것입니다. Compose 장면은 거기서 아무것도 받지 않고, FR-27의 파일 놓기도 영역 밖에서만 받습니다. 포인터가 장면에서 뷰로 들어가면 장면이 hover하던 노드는 포인터가 나간 것으로 처리됩니다(FR-46의 `Exit`). 돌아오면 다시 들어온 것으로 처리됩니다. 구멍 안의 입력은 장면의 것입니다. 키와 IME는 키보드 포커스를 가진 쪽이 받습니다. macOS 메뉴 막대의 키(`performKeyEquivalent`)는 뷰가 포커스를 가져도 지금처럼 앱 메뉴에 갑니다. 그 밖에 앱 단축키를 뷰에서 앱으로 넘기는 일은 뷰를 만든 쪽이 합니다(웹뷰 크레이트는 페이지가 처리하지 않은 keydown을 넘깁니다). 이 위젯은 키를 가로채지 않습니다.
- **여러 개.** 한 창에 `NativeView`를 몇 개든 둘 수 있습니다. 서로 겹치면 나중에 붙인 뷰가 위입니다. 나중에 순서를 바꾸는 명령은 없습니다. 플랫폼 뷰를 다시 넣으면 키 포커스를 잃기 때문입니다.
- **플랫폼.** macOS Kotlin/Native가 먼저입니다(포크 #207). GraalVM macOS 경로에도 슬롯이 있습니다. 소유자가 2026-12-01에 2026-11-13의 결정(슬롯 없음, `nativeViews == null`, 포크 #208)을 다시 열어 바꿨습니다: "다시 열어 만듦". 그래서 `WebView`(FR-92)가 모든 경로에서 동작합니다. 포크가 그 창에 슬롯을 냈고, 렌더러의 GraalVM 창 셋(macOS, Windows, Linux)이 그 슬롯을 `GraalNativeViewWindow`로 잇습니다(`GraalNativeViewWindowTest`, 실제 macOS 창은 포크의 `appkit_native_views_test.m`, 포크 CI 51993889740). Windows(최상위 HWND의 자식, `dxc_surface`의 형제), Linux X11(최상위 창의 자식 X 창), Android(Compose `AndroidView`), iOS(`UIKitView`)도 같은 와이어를 씁니다(#932). Web의 자리는 아래 "Web 자리"가 정합니다.
- **Web 자리(`Agreed`, [owner, 2026-12-04], [leader, 2026-12-04]).** 웹 대상에서는 Renderer(Kotlin/Wasm)가 Compose 캔버스 위에 덮개 요소 하나(`position: fixed`, 페이지 전체, `pointer-events: none`)를 두고, 그 안에 뷰마다 담는 요소 하나를 둔다. 와이어는 데스크톱과 같다. 새 태그는 없고 `NativeParentKind`에 값 하나가 더해진다.
  - **부모 핸들.** `NativeViewParent`의 `kind`는 새 값 `Dom = 6`이고, `handle`은 덮개 요소의 번호 1이다. `scale`은 `window.devicePixelRatio`다.
  - **핸들은 요소 등록부의 번호다.** 페이지 전역의 등록부 `globalThis.__composeRustNativeViews`(번호에서 `HTMLElement`로 가는 `Map`)에 Host가 자기 요소를 넣고 받은 번호(2 이상)를 `AttachNativeView`의 `handle`로 보낸다. 번호 1은 덮개 요소의 것이다. Host는 Rust API `ui::web::register_element(&HtmlElement) -> NativeHandle`과 `ui::web::unregister_element(NativeHandle)`로 등록한다. 이것은 Host가 자기 DOM 바인딩으로 하는 일이고 경계 호출이 아니다. 이 두 함수는 `web-sys`를 쓰고, `web-sys`는 기능 `web-dom` 아래의 선택 의존성이며 wasm32에서만 들어간다. `webview`는 `web-dom`을 켜므로, `WebView` 없이 `NativeView`에 자기 DOM 요소를 넣는 앱은 `web-dom`만 켜면 된다. 경계 호출 길에는 JS가 없다(PR-6). 등록부에 없는 번호는 `NATIVE_VIEW_REJECTED`다.
  - **자리와 보이는 영역.** Renderer는 `setFrame`의 물리 픽셀을 `devicePixelRatio`로 나눈 CSS 픽셀로 요소를 놓는다. 조상의 자르기와 구멍은 담는 요소의 `clip-path`(`evenodd` 규칙의 `path()`, 구멍은 둥근 사각형)로 만든다. 브라우저는 `clip-path` 밖에서 포인터를 받지 않으므로, 구멍 안의 입력은 캔버스의 것이 된다. 같은 프레임 규칙은 데스크톱과 같다.
  - **포커스.** 요소 안의 `focusin`은 `NativeViewFocus(1)`, `focusout`으로 포커스가 요소 밖으로 나가면 `NativeViewFocus(0)`이다. `FocusNativeView`는 요소의 `focus()`와 캔버스의 `focus()`다.
  - **떼기.** 요소를 덮개에서 빼되 등록부에서는 지우지 않는다. 요소의 주인은 Host다.
  - Renderer가 스스로 만든 요소(FR-92의 `<iframe>`)는 등록부를 거치지 않고 Renderer 안에서 같은 자리에 붙는다.
  - 수용 기준은 아래 16, 17이다.
- **macOS 창의 배경 재질.** macOS에서 네이티브 뷰가 하나라도 보이는 동안, 창은 배경 재질을 키 창이 아닌 창처럼 그립니다. 창 뒤의 내용을 실시간으로 흐리게 하지 않습니다. 실시간 흐림이 켜져 있으면 창 서버가 뷰의 새 자리와 같은 차례의 프레임을 언제나 함께 합성하지는 않기 때문입니다. 이 방식은 잠정적이며 포크가 추적합니다(포크 #233, #239).
- **오류(NFR-7).** 모두 `ProtocolError`로 보고하고 그 레코드만 버리며, 배치의 나머지는 적용되고 프로세스는 죽지 않습니다.
  - 없는 `node_id`는 `TableError.UNKNOWN_NODE`입니다.
  - `NativeView`가 아닌 노드에 온 명령은 새 코드 `TableError.NOT_NATIVE_VIEW`(21)입니다.
  - 창이 받지 않은 핸들(`attach`가 거짓: 종류가 틀렸거나 이미 다른 노드에 붙음)은 새 코드 `TableError.NATIVE_VIEW_REJECTED`(22)입니다.
  - 슬롯이 없는 플랫폼은 새 코드 `TableError.NATIVE_VIEW_UNSUPPORTED`(23)입니다.
  - `NativeView` 아닌 노드에 붙은 `NativeVisible`이나 `OnNativeViewFocus`는 기존 `TableError.UNSUPPORTED_PROPERTY`입니다.
  - 길이가 맞지 않는 레코드는 `InvalidRecordLength`입니다.
- **Host API.**
  - `NativeView!(handle, modifier, visible, on_focus_change)` 위젯;
  - `runtime::Batch::attach_native_view(node_id, NativeHandle)`, `runtime::Batch::focus_native_view(node_id, bool)`;
  - `EventPayload::NativeViewParent { handle, kind, scale }`, `EventPayload::NativeViewFocus { focused }`;
  - `NativeHandle(u64)`와 `NativeParentKind`.
  - 경계 함수는 늘지 않습니다(PR-2).
- **번호.** 앞선 사용분은 이렇습니다.
  - 명령: 35와 36이 FR-80, 이벤트: 60이 FR-80, 속성: 186이 FR-80이고 187~189는 다른 작업(OverflowWrap, Snap, MaxHeightFraction)이 예약했으며, 위젯: 47이 `Popover`, `TableError`: 20이 FR-80입니다.
  - 그래서 이 항목은 명령 37과 38, 이벤트 61과 62, 속성 190과 191, 위젯 48, `TableError` 21~23을 씁니다.
  - 스키마 서술 문자열 끝에 더하므로 **스키마 해시가 바뀝니다**. 다른 항목이 먼저 병합되면 FR-80과 같은 규칙으로 서술 문자열의 순서만 태그 순서에 맞춥니다.
- **구현 범위.**
  - 스키마와 codegen, Rust 인코더와 디코더, `ui` 위젯, 프로토콜 벡터;
  - 데스크톱 Kotlin 렌더러의 `HostNativeView`: `onGloballyPositioned`로 자리를 정하고, 조상의 자르기와 위에 그려지는 층의 구멍을 계산하고, 포커스와 hover를 연결합니다;
  - `android-kotlin`의 `NodeTable`과 `AndroidNativeViewWindow`(Compose `AndroidView`).

수용 기준. 시험은 웹뷰 없이 평범한 플랫폼 뷰(macOS에서는 단색 `NSView`와 `NSTextField`)로 합니다.
1. `AttachNativeView`, `FocusNativeView`가 `mutations.bin`에, `NativeViewParent`, `NativeViewFocus`가 `events.bin`에 레코드로 더해지고, Rust와 Kotlin이 같은 바이트로 왕복합니다(시험 이름 fr81_native_view_records_round_trip_through_the_protocol_vectors). [**증명됨**: `fr81_native_view_records_round_trip_through_the_protocol_vectors`, macOS Kotlin/Native, #698]
2. `NativeView`가 없는 트리의 배치 바이트와 이벤트는 이 항목 전과 같습니다(시험 이름 fr81_tree_without_native_view_is_unchanged). [**증명됨**: `fr81_tree_without_native_view_is_unchanged`, macOS Kotlin/Native, #698]
3. macOS Kotlin/Native에서 `NativeView`가 처음 들어온 창은 `NativeViewParent`를 한 번 보내고, 핸들은 0이 아니며 `kind`는 `AppKit`, `scale`은 창의 backing scale입니다(시험 이름 fr81_parent_handle_is_reported_once_per_window). [**증명됨**: `fr81_parent_handle_is_reported_once_per_window`, macOS Kotlin/Native, #698]
4. 붙인 `NSView`의 frame은 노드의 `boundsInWindow`와 같습니다. 부모 `ScrollColumn`을 100px 스크롤한 프레임에 frame의 y도 100px 움직입니다(시험 이름 fr81_view_follows_layout_and_scroll_in_the_same_frame). [**증명됨**: `fr81_view_follows_layout_and_scroll_in_the_same_frame`, macOS Kotlin/Native, #698]
5. 절반이 스크롤 밖으로 나간 노드의 뷰는 보이는 절반만 그려지고, 완전히 나가면 숨습니다(창 이미지 읽기, 시험 이름 fr81_view_is_clipped_by_its_ancestors). [**증명됨**: `fr81_view_is_clipped_by_its_ancestors`, macOS Kotlin/Native, #698]
6. 뷰 위로 연 둥근 `Popover`는 구멍을 만들고, 창 이미지에서 그 자리(모서리 포함)에 `Popover`가 보입니다. 닫으면 구멍이 사라집니다(시험 이름 fr81_overlay_above_the_view_shows_through_a_rounded_hole). [**증명됨**: `fr81_overlay_above_the_view_shows_through_a_rounded_hole`, macOS Kotlin/Native, #698]
7. `NativeVisible=false`는 뷰를 숨기고 떼지 않습니다. `NSTextField`에 친 글자가 참으로 돌린 뒤에도 남아 있습니다(시험 이름 fr81_hidden_view_keeps_its_state). [**증명됨**: `fr81_hidden_view_keeps_its_state`, macOS Kotlin/Native, #698]
8. 뷰를 누르면 `NativeViewFocus(1)`이 오고 포커스를 가졌던 Compose `TextField`는 포커스를 잃습니다. `FocusNativeView(0)`은 포커스를 장면에 돌려주고 `NativeViewFocus(0)`이 옵니다(시험 이름 fr81_focus_moves_between_the_view_and_the_scene). [**증명됨**: `fr81_focus_moves_between_the_view_and_the_scene`, macOS Kotlin/Native, #698]
9. 포커스를 가진 뷰의 노드를 지우거나 숨기면 `NativeViewFocus(0)`이 오고 장면이 포커스를 받습니다. 창의 비활성화와 재활성화는 0과 1을 보냅니다(시험 이름 fr81_focus_returns_to_the_scene_on_remove_hide_and_deactivate). [**증명됨**: `fr81_focus_returns_to_the_scene_on_remove_hide_and_deactivate`, macOS Kotlin/Native, #698]
10. 포인터가 hover 중인 Compose 노드에서 뷰로 들어가면 그 노드에 `Exit`가 오고, 뷰 안에서는 장면이 포인터 이벤트를 받지 않으며, 장면의 커서 갱신이 뷰의 커서를 덮지 않습니다(시험 이름 fr81_pointer_inside_the_view_belongs_to_the_view). [**증명됨**: `fr81_pointer_inside_the_view_belongs_to_the_view`, macOS Kotlin/Native, #698]
11. 겹친 두 `NativeView`는 나중에 붙인 쪽이 위에 그려집니다(시험 이름 fr81_later_attached_view_is_above). [**증명됨**: `fr81_later_attached_view_is_above`, macOS Kotlin/Native, #698]
12. `handle=0`이나 노드 삭제 뒤에 뷰는 창에서 빠지고 파괴되지 않습니다(Host가 쥔 `NSView`가 살아 있음, 시험 이름 fr81_detach_removes_without_destroying). [**증명됨**: `fr81_detach_removes_without_destroying`, macOS Kotlin/Native, #698]
13. 없는 노드는 `UNKNOWN_NODE`, `Box`에 온 명령은 `NOT_NATIVE_VIEW`, 이미 붙은 핸들은 `NATIVE_VIEW_REJECTED`, 슬롯이 없는 창의 `AttachNativeView`는 `NATIVE_VIEW_UNSUPPORTED`로 보고되고, 같은 배치의 나머지 레코드는 적용되며 프로세스는 계속 돕니다(시험 이름 fr81_native_view_errors_are_protocol_errors). [**증명됨**: `fr81_native_view_errors_are_protocol_errors`, macOS Kotlin/Native, #698]
14. 손으로 하는 확인(§6과 같이 자동화할 수 없음): 붙인 `NSTextField`에 한국어 IME로 조합하면 조합과 후보 창이 그 필드에 나타나고 Compose의 필드에는 아무것도 들어가지 않습니다. 포커스를 장면에 돌리면 Compose 필드의 IME가 그대로 동작합니다. [**손 확인 대기**: 소유자 확인 항목(darkpyonix#141)]
15. 성능: `NativeView` 넷을 둔 창에서 스크롤하는 동안의 프레임 시간이 그것이 없는 같은 창보다 NFR-9의 예산(10%) 안에서 늘고, 측정값을 이 항목 옆에 적습니다(시험 이름 fr81_native_views_stay_inside_the_frame_budget). [**증명됨**: `fr81_native_views_stay_inside_the_frame_budget`, macOS Kotlin/Native, #698]
    - **측정값(2026-12-27, CI 실행 52161807056, 프레임마다 더해진 시간).** macOS -0.103 ms(표준 오차 0.246, 허용 0.452), Linux -0.002 ms(0.022, 허용 0.117), Windows 0.035 ms(0.030, 허용 0.123), 웹 0.053 ms(0.020, 허용 0.096)입니다. Linux, Windows, 웹의 시험(`fr81_native_views_stay_inside_the_frame_budget_linux`, `_windows`, `_web`)은 CI에서 값을 기록만 하고 판정하지 않습니다. Android와 iOS는 아직 재지 않았습니다(#932).
    - 측정값(2026-11-16, macOS arm64, 창 핀 a187dd1e, 디버그 빌드, 다섯 번 실행): 뷰가 없을 때 프레임 시간 1.34~1.43ms, 뷰 넷일 때 1.47~1.51ms입니다. 뷰 넷의 비용은 프레임당 0.08~0.14ms이고, 허용치(뷰 없는 값의 10% + 0.05ms)까지 가장 가까웠던 실행의 여유는 0.04ms입니다. 여유가 얇으므로 이 시험이 다시 실패하면 잡음이 아니라 비용이 늘어난 것으로 읽습니다. 같은 기기가 평소 부하를 받는 상태에서(2026-11-16, 두 커밋에서 서른 쌍) 뷰 넷의 비용은 프레임당 평균 0.166ms이고, 이때 뷰 없는 프레임 시간은 평균 1.92ms, 허용치는 0.242ms입니다. 한 쌍의 차이는 약 0.3ms씩 흔들리고, 두 화면을 재는 순서에 따른 차이는 없습니다([leader 승인: 기록] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)).
    - #855의 비교(2026-11-19, macOS arm64, 디버그 빌드, 같은 기기와 같은 세션, 부하가 큰 상태): 고치기 전(창 핀 146d920b)의 뷰 넷 비용은 프레임당 0.132ms(표준오차 0.025ms), 뷰 없는 프레임 시간 1.757ms, 허용치 0.225ms입니다. 고친 뒤(창 핀 07ab59eb, 위치만 바뀐 뷰는 `setFrameOrigin:`으로 옮기고 위에 가린 것이 없으면 구멍 목록을 만들지 않음)는 0.138ms(표준오차 0.025ms), 1.732ms, 허용치 0.223ms입니다. 차이는 잡음 안에 있어 줄었다고 볼 수 없습니다. 포크의 측정에서 줄어든 몫은 뷰 넷에 프레임당 10~15µs로, 이 방법의 표준오차보다 작습니다. 뷰마다 드는 비용의 대부분은 뷰의 frame이 바뀔 때 AppKit이 창의 드래그 여백을 다시 계산하는 일(`_resetDragMarginsIfNeeded`)과 그에 따른 Core Animation 반영입니다. 레이어 위치만 옮기면 프레임당 29~33µs로 더 싸지만, NSView의 frame이 그려진 자리와 달라져 히트 테스트와 접근성 frame이 어긋나므로 쓰지 않습니다([leader 승인: 기록] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)).
    - 재는 방법: 뷰가 없는 화면을 재고 바로 이어서 뷰 넷인 화면을 재는 한 쌍을 열두 번 되풀이합니다. 비용은 쌍마다 잰 차이(뷰 넷 빼기 뷰 없음)의 평균이고, 허용치는 뷰 없는 값 평균의 10% + 0.05ms입니다. 비용에서 그 평균의 표준오차 두 배를 뺀 값이 허용치보다 크면 실패합니다. 이 방법은 기준을 프레임당 약 0.3ms의 분해능으로 확인합니다. 허용치를 그보다 적게 넘는 비용은 감당할 수 있는 표본에서 잡음과 구별되지 않습니다. 구별하려면 약 65쌍, 10분 가량의 측정이 필요합니다. 방법이 실제 비용에서 실패한다는 것은 따로 시험합니다: 뷰 넷인 화면의 스크롤 프레임마다 뷰 없는 화면만큼(0.5ms 이상)의 시간을 일부러 더하면 판정이 예산 초과로 나와야 하고, 이 시험은 CI에서도 판정합니다(시험 이름 fr81_the_frame_budget_method_catches_an_added_cost). 판정 규칙 자체는 창 없이 시험합니다(fr81_frame_budget_does_not_tell_an_overrun_inside_the_noise_from_noise_by_design 등). 어느 측정이든 프레임이 서른 장에 못 미치면 실패합니다([leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)).
    - CI 러너에서는 두 값을 "budget not judged on CI"라는 말과 함께 찍고 판정하지 않습니다(환경 변수 `CI`가 `true`일 때). 공유 러너의 프레임 시간은 예산의 10%보다 크게 흔들립니다. 프레임이 모자라면 CI에서도 실패합니다. 예산은 개발자 기기와 병합 게이트에서 판정합니다([leader, provisional] (darkpyonix leader, 2026-11-16)).
16. Web(헤드리스 Chromium): 등록부에 넣은 `<div>`를 붙이면 `NativeViewParent`가 `kind=Dom`, `handle=1`로 한 번 오고, 요소가 노드의 사각형을 따라 같은 프레임에 움직이며, 스크롤 밖으로 나간 절반과 위에 연 `Popover`의 둥근 구멍이 `clip-path`로 가려지고 구멍 안의 누름은 캔버스로 간다(시험 이름 fr81_web_slot_places_clips_and_holes_a_dom_element).
17. Web: 요소 안의 `focusin`과 밖으로의 `focusout`이 `NativeViewFocus(1)`과 `(0)`을 보내고, 떼기는 요소를 덮개에서 빼되 등록부에 남기며, 등록부에 없는 번호는 `NATIVE_VIEW_REJECTED`다(시험 이름 fr81_web_slot_focus_detach_and_rejection).
- **macOS 밖의 증거(2026-12-27).** 배치, 자르기, 구멍, 숨김, 겹침, 오류를 정하는 코드는 모든 플랫폼이 공유하고 JVM의 `fr81_*` 시험이 확인합니다. 아래는 플랫폼마다 다른 부분입니다. 렌더러의 실행은 CI 51991514139(9d7e62c47)이고, Windows 렌더러만 CI 51922386020(1e4e7071e)입니다.
    - Windows: 렌더러의 연결은 `WindowsNativeViewWindowTest` 여섯이, 실제 HWND의 배치, 자르기, 구멍, 겹침, 포인터, 포커스, 떼기는 포크의 `win32_shared_test.c`(FR-81의 실제 창 시험, 포크 CI 51961374555, Windows 2022와 2025)가 확인합니다.
    - Linux X11: 렌더러의 연결은 `LinuxNativeViewWindowTest` 여섯이, 실제 X 창은 포크의 `LinuxNativeViewsTest`와 `LinuxNativeViewSlotTest`(포크 CI 51904442652)가 확인합니다.
    - Android: 에뮬레이터의 `fr81_android_view_is_composed_with_android_view_not_an_overlay`와 `fr81_android_window_deactivation_sends_focus_zero_then_one`.
    - iOS: 시뮬레이터의 `fr81_ios_*` 셋.
    - Web: 기준 16과 17의 시험.
    - 남은 것: 기준 14의 손 확인을 macOS 밖의 플랫폼에서도 합니다. 기준 15의 프레임 비용은 macOS에서만 쟀고, 나머지 플랫폼에서도 재야 합니다.

### FR-82 HiDPI 선명도: 장치 픽셀로 그리고, 배율이 바뀌면 새 배율로 다시 그립니다 (`Agreed`, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md), 이슈 #18)

> **1.0 작업(소유자, 2026-11-21).** 아래 "2026-11-13 당시 코드와의 차이"에 적은 빈자리(macOS 두 창의 배율 변경 알림, macOS GraalVM 창의 밀도, Linux의 두 창)와 캡처 시험(기준 1에서 8)은 1.0에 들어갑니다. 창 쪽 빈자리는 모두 채워졌고(기준 9 아래의 "여섯 창 경로 현황"), 남은 것은 기준 9의 손 확인입니다(이슈 #18).

소유자 보고(2026-09-23/24): Windows에서 주 모니터 200%, 보조 모니터 125% 둘 다 흐릿하고, macOS에서는 둥근 도형이 계단처럼 보입니다. 지금 SPEC에서 DPI를 다루는 것은 Windows 매니페스트(FR-22.6의 13번), 안전 영역이 DPI를 반영하는 것(FR-19), 밀도 보고(FR-43.1)뿐이고, 화면에 나온 픽셀이 선명한지는 어느 항목도 정하지 않습니다. 이 항목이 그것을 정합니다. 창 코드는 포크 소관이므로(FR-19.8, INTENT D19) 창 쪽 수정은 포크의 커밋으로 들어가고, 이 저장소는 렌더러의 연결부와 검사를 가집니다.

- **배율 `s`**는 장치 픽셀 ÷ dp입니다. Windows는 창이 있는 모니터의 DPI ÷ 96(100% = 1.0, 125% = 1.25, 150% = 1.5, 200% = 2.0), macOS는 창의 `backingScaleFactor`, Linux(X11)는 `Xft.dpi` ÷ 96이고 값이 없으면 1.0입니다. 장면의 밀도는 `s × k`이며 `k`는 FR-43의 확대 배율입니다.
- **적용 범위**는 데스크톱 창 여섯 경로입니다: Windows, macOS, Linux 각각의 Kotlin/Native 창과 GraalVM 창.

**선명하다는 것은 아래 넷이 모두 참이라는 뜻입니다.**

1. **장치 픽셀 표면.** Skia가 그리는 표면은 창 클라이언트 영역의 장치 픽셀 크기(dp 크기 × `s`, 반올림)이고, 그 표면의 한 픽셀이 화면의 한 픽셀입니다. dp 크기로 그린 뒤 OS, DWM, 스왑체인, Core Animation이 늘리는 경로는 없습니다. Windows의 `DXGI_SCALING_STRETCH`는 버퍼와 표면 창의 크기가 같아 1:1인 동안만 허용되고, 크기가 다른 버퍼가 화면에 나오면 실패입니다. macOS는 `contentsScale`이 `backingScaleFactor`와 같고 drawable을 늘리지 않습니다.
2. **OS의 배율 가상화가 없습니다.** Windows 프로세스는 첫 창을 만들기 전에 per-monitor v2 DPI 인식 상태입니다. 매니페스트(FR-22.6의 13번)가 없는 빌드(`-gnu` 대상, `windows-manifest` 기능을 끈 앱)도 런타임 호출로 같은 상태가 됩니다.
3. **배율 변경을 따라갑니다.** 창이 다른 배율의 모니터로 가거나 OS 배율이 바뀌면(Windows `WM_DPICHANGED`, macOS 창의 백킹 속성 변경 알림, Linux `Xft.dpi` 변경), 입력이 없어도 프레임이 요청되고, 그 프레임은 새 `s`에 맞는 새 크기의 표면에 새 밀도로 그려집니다. 창의 dp 크기는 그대로입니다(Windows는 `WM_DPICHANGED`가 제안한 사각형을 씁니다). `DensityChanged`(FR-43.1)가 한 번 옵니다. 이전 배율의 프레임을 창 서버가 늘려 보여 주는 상태가 남으면 실패입니다.
4. **도형과 글자의 앤티앨리어싱.** 렌더러는 Compose의 기본(채움, 획, 클립 모두 앤티앨리어싱)을 끄지 않습니다. 원, 둥근 모서리, 둥근 클립의 가장자리에는 중간 값의 픽셀이 있습니다. 글자는 Compose의 플랫폼 기본 래스터 설정(`FontRasterizationSettings.PlatformDefault`)을 따릅니다. 기준은 같은 배율에서 손으로 쓴 Compose와 같은 그림이라는 것이고(NFR-9), Windows 네이티브 앱의 ClearType과 같은 그림은 기준이 아닙니다. Compose의 Windows 기본은 회색조 앤티앨리어싱이라 ClearType보다 부드러워 보입니다. 이것을 바꿀지는 소유자가 정할 일이고, 이 항목은 정하지 않습니다.

**비율 배율의 한계.** 125%와 150%에서 1dp는 1.25, 1.5 장치 픽셀이고, Compose는 픽셀에 맞추지 않으므로 1dp 선의 가장자리를 앤티앨리어싱으로 그립니다. 이것은 Compose 자체의 그림이고 늘린 그림의 흐림이 아닙니다. 그래서 비율 배율에서는 "화면의 픽셀이 Compose가 그 배율로 화면 밖에서 그린 픽셀과 같다"를 보고, 선이 장치 픽셀에 정확히 맞는지는 정수 배율에서만 봅니다.

**시험 장면.** 흰 바탕에 (가) x = 10dp에서 시작하는 폭 1dp의 검은 세로 막대, (나) y = 10dp에서 시작하는 높이 1dp의 검은 가로 막대, (다) 지름 40dp의 검은 원, (라) 반지름 12dp로 둥글게 자른 검은 사각형, (마) 16sp 검은 글자 "Hg"를 둡니다. 막대는 dp 정수 좌표에 있으므로 정수 배율에서 경계가 장치 픽셀 경계에 떨어집니다. 렌더러의 진단 장면으로 두며, 앱 API는 늘지 않습니다.

**2026-11-13 당시 코드와의 차이(그날의 코드 조사 기록).** 아래 빈자리는 그 뒤에 모두 채워졌습니다. Windows의 두 창은 1번에서 3번까지를 코드상 갖추고 있습니다. 보고 당시의 Windows 창은 AWT 창이었고(19.6의 2026-09-24 기록), 툴킷 없는 창은 2026-09-25, 매니페스트는 2026-10-03에 들어왔으므로 보고된 흐림은 DPI를 모르는 프로세스를 Windows가 늘려 그린 것으로 보이지만, 실제 화면에서 다시 확인하지 않았습니다. 다음은 그때 없던 것입니다(모두 이슈 #18).
- macOS의 두 창 모두 백킹 배율이 바뀌었다는 알림을 듣지 않아, 다른 배율의 화면으로 옮긴 뒤 다음 프레임이 요청될 때까지 이전 프레임이 늘려져 보입니다(포크).
- macOS GraalVM 창은 drawable의 배율을 크기가 바뀔 때만 고치고(포크), 장면의 밀도를 창을 만들 때 한 번만 정합니다(이 저장소 `AppKitWindow.kt`).
- Linux Kotlin/Native 창은 배율이 언제나 1.0이고, Linux GraalVM 창은 `Xft.dpi`를 시작할 때 한 번만 읽습니다(포크).

수용 기준. 시험 이름 뒤에 그 기준을 어디서 확인하는지 적습니다. CI의 Windows는 `windows-latest`에서 WARP로 그립니다. 장치를 만들 수 있는 그래픽 카드가 없으면 창이 스스로 WARP를 고릅니다. 그리고 배율은 `.github/scripts/set-display-scale.c`로 바꿉니다. CI의 Linux는 Xvfb에 `xrdb`로 `Xft.dpi`를 정합니다.

1. **표면 크기와 밀도.** 각 창 경로에서 첫 프레임과 배율이 바뀐 뒤의 첫 프레임의 표면 픽셀 크기가 클라이언트 영역의 장치 픽셀 크기와 같고, 장면의 밀도가 `s`(`k = 1`)와 같습니다. 창 시작 보고에 실린 값으로 확인합니다(fr82_surface_is_device_pixels_at_every_scale). CI: Windows 100/125/150/200%, Linux `Xft.dpi` 96/120/144/192, macOS는 기준 8.
2. **화면이 그린 것과 같습니다(늘림 없음).** 시험 장면이 자리 잡은 뒤의 화면 캡처(Windows는 DWM이 합성한 데스크톱에서 `DwmFlush` 뒤에 클라이언트 영역을 복사, macOS는 `kCGWindowImageBestResolution`의 `CGWindowListCreateImage`, Linux는 `XGetImage`)가 클라이언트 영역의 장치 픽셀 크기이고, 그 프레임에 그린 픽셀과 채널당 평균 차이 1 이하, 8을 넘게 다른 픽셀 0.1% 이하로 같습니다(fr82_screen_matches_the_drawn_frame). CI: 기준 1과 같은 배율.
3. **정수 배율의 선.** `s` = 1과 2에서 1dp 막대는 정확히 `s`개 장치 픽셀 폭의 검정(모든 채널 8 이하)이고, 그 양옆 픽셀은 흰색(모든 채널 247 이상)입니다. 회색 번짐이 없습니다(fr82_one_dp_line_is_whole_device_pixels_at_integer_scales). CI: Windows 100%와 200%, Linux 96과 192, macOS는 기준 8.
4. **비율 배율은 화면 밖 Compose와 같습니다.** `s` = 1.25와 1.5에서 화면 캡처가 같은 장면을 Compose가 밀도 `s`로 화면 밖에서 그린 그림(`ImageComposeScene`, 같은 글꼴과 래스터 설정)과 기준 2의 허용치로 같습니다. 같은 비교를 "밀도 1로 그려 `s`배 늘린 그림"에도 하여 그 차이가 허용치보다 크다는 것을 함께 보입니다. 시험이 늘린 그림을 알아볼 수 있다는 증거입니다(fr82_fractional_scale_matches_offscreen_compose). CI: Windows 125%와 150%, Linux 120과 144.
5. **앤티앨리어싱.** 원과 둥근 클립의 가장자리를 따라 중간 값(16에서 239)의 픽셀이 있고, 가장자리를 법선 방향으로 가로지르는 전이 폭이 1에서 2 장치 픽셀입니다. 글자 "Hg"의 세로 획 가장자리의 전이 폭은 2 장치 픽셀 이하입니다. 늘린 그림은 이 폭이 `s`배로 넓어집니다(fr82_curved_edges_are_antialiased, fr82_glyph_edges_are_not_blurred). CI: 기준 1과 같은 배율.
6. **실행 중 배율 변경.** 앱을 200%에서 띄운 채 OS 배율을 125%로 바꾸면(창에 `WM_DPICHANGED`가 옵니다. 모니터를 옮길 때와 같은 메시지입니다) 입력 없이 2초 안에 새 배율의 표면으로 다시 그려지고, 125%에서 기준 1, 2, 4가 통과하며, 창의 dp 크기가 1dp 안에서 그대로이고, `DensityChanged(1.25)`가 한 번 옵니다. 다시 200%로 바꾸면 기준 1, 2, 3이 200%에서 통과합니다(fr82_scale_change_redraws_at_the_new_scale). CI: Windows, 그리고 Linux에서 `Xft.dpi`를 192에서 120으로 실행 중에 바꾸는 것. macOS는 기준 8.
7. **Windows 프로세스의 DPI 인식.** 매니페스트를 품은 앱과 `windows-manifest` 기능을 끈 앱 모두에서, 첫 창이 만들어질 때 그 창의 DPI 인식 문맥이 per-monitor v2이고(`GetAwarenessFromDpiAwarenessContext(GetWindowDpiAwarenessContext(hwnd))`가 `DPI_AWARENESS_PER_MONITOR_AWARE`이고 `AreDpiAwarenessContextsEqual`로 v2와 같음), 200%에서 `GetDpiForWindow`가 192입니다(fr82_windows_process_is_per_monitor_v2_before_the_first_window). CI: Windows.
8. **macOS 2배.** macOS 러너의 가상 디스플레이가 HiDPI 모드(`kCGDisplayShowDuplicateLowResolutionModes`로 받은 `CGDisplayCopyAllDisplayModes` 가운데 픽셀 폭이 점 폭의 두 배인 모드)를 주면, 공개 API `CGConfigureDisplayWithDisplayMode`로 1배와 2배를 오가며 기준 1, 2, 3, 5와 기준 6의 macOS판(1배에서 2배로, 2배에서 1배로)을 CI에서 확인합니다(fr82_macos_scales_one_and_two). 러너가 그런 모드를 주지 않으면 이 기준은 손 확인이고, CI 로그가 받은 배율을 적습니다. 어느 쪽인지는 구현의 첫 단계에서 러너로 확인해 보고합니다. **확인 결과(2026-12-26, CI 실행 51820927794, 작업 160207675899): 러너의 화면은 1024x768 1배이고, 모드 12개 가운데 HiDPI 모드가 없습니다. 그래서 이 기준은 손 확인이며 기준 9의 (나)와 함께 봅니다.**
9. **실제 화면에서의 손 확인.** 자동화할 수 없습니다. CI 러너에는 가상 모니터가 하나뿐이라 모니터 사이를 옮기는 일과 실제 패널에서의 모습은 사람이 봅니다. (가) Windows: 200% 주 모니터와 125% 보조 모니터가 있는 기기에서 창을 끌어 두 모니터를 오가고, 양쪽에서 시험 장면과 샘플이 선명하며, 옮긴 뒤 입력 없이도 새 배율로 다시 그려집니다. (나) macOS: Retina 내장 화면과 1배 외장 모니터를 오가며 같은 것을 봅니다. 둥근 도형의 가장자리가 계단이 아닙니다. (다) 각 배율의 스크린숏을 기록합니다(FR-19.8의 2번과 같은 방식). 사람이 확인한 날짜와 기기를 이 항목에 적습니다(fr82_hand_check_on_real_displays, 수동).
10. 기준 1에서 7이 여섯 창 경로 모두에서 통과합니다. 경로 하나를 이 기준에서 빼는 것(예: 그 플랫폼에 GraalVM 창을 더는 내놓지 않는 경우)은 소유자가 정하고 이 항목에 적습니다.
    - **여섯 창 경로 현황 (2026-11-22)**:
      1. Windows Kotlin/Native (`renderer/windows`, `Win32Window.kt` + 포크 `win32_dpi.h` #243): 기준 1-7을 PR #726 CI(`fr82_*`)에서 검증.
      2. Windows GraalVM (`renderer/desktop/src/Win32Window.kt`): 동일한 `win32_window.c` / `win32_dpi.h` 경유, per-monitor v2 및 `WM_DPICHANGED` 반영.
      3. Linux Kotlin/Native (`renderer/linux/src/LinuxWindow.kt`): `Xft.dpi` 변경 시 즉시 재그리기, 기준 1-6을 PR #726 CI(`fr82_*`)에서 검증.
      4. Linux GraalVM (`renderer/desktop/src/LinuxWindow.kt` + 포크 `1.11.1-ext.4` X11 창): 동일한 `Xft.dpi` 배율 추적 경로 사용.
      5. macOS Kotlin/Native (`renderer/macos` + 포크 `MacosWindow.kt`): 백킹 배율 변경 알림(`viewDidChangeBackingProperties` / `backingChanged()`, 포크 커밋 `fb10df02c0a`, `WINDOW_REVISION=98002181`에 포함)으로 즉시 재그리기, 실제 다중 모니터 손 확인은 darkpyonix#141에 남깁니다.
      6. macOS GraalVM (`renderer/desktop/src/AppKitWindow.kt` + 포크 `appkit_window.m`): `WindowBackingScale`로 매 프레임 및 크기/배율 변경을 추적(`WindowBackingScaleTest`), 포크 `appkit_window.m`의 `viewDidChangeBackingProperties`(`fb10df02c0a`)가 즉시 `contentsScale`/`drawableSize`를 갱신하고 재그리기를 요청합니다. 제외된 경로는 없습니다.

### FR-55 누를 수 있는 컨테이너 (`Agreed`, 이슈 #372)

요청한 쪽: darkpyonix-ember#220(Ember UI를 compose-rust 위에 올리는 일). 포인터 구독(FR-46)만으로 만든 `Box`는 키보드 포커스, 키 활성화, 접근성 역할을 잃습니다. 눌리는 면은 컨트롤이어야 합니다.

- `Row`, `Column`, `Box`, `Card`, `Surface`, `ScrollColumn`, `ScrollRow`의 빌더에 `on_click(impl FnMut() + 'static)`이 있습니다. 호출하면 그 노드에 `OnClick` 핸들러가 실립니다. 호출하지 않은 컨테이너에는 `OnClick`이 없고 아무것도 달라지지 않습니다.
- **`Modifier::clickable`은 만들지 않습니다.** `ui::Modifier`는 `Copy` 값이라 클로저를 담을 수 없습니다. 클로저는 빌더가 갖고, 와이어에는 `OnClick` 속성(핸들러 id)으로 나갑니다. `schema::Modifier::Clickable`은 rsx 경로(dioxus-compose)가 계속 씁니다.
- Renderer는 `OnClick` 핸들러가 있는 컨테이너와 `Clickable` 수정자가 있는 노드를 같은 방식으로 버튼으로 만듭니다. 한 노드에 둘 다 있으면 `Clickable` 쪽만 적용됩니다(핸들러가 한 번만 돕니다).
  - 키보드 포커스를 받습니다. Tab 순회에 들어가고, 눌러도 포커스가 옵니다.
  - 포커스를 가진 채 Enter 또는 Space를 누르면 `Clicked`가 한 번 갑니다.
  - 접근성 역할은 버튼이고 클릭 동작을 가집니다. 자손의 텍스트는 이름으로 합쳐집니다.
  - 마우스를 올리면 `OnSurface` 색이 8%로 노드의 면 위에 덮입니다. 누르는 동안의 모습은 디자인 시스템이 정합니다(FR-51). Material 3에서는 리플 하나뿐이고, 그 위에 층을 더하지 않습니다. 키보드(또는 프로그래밍 방식 포커스 요청)로 포커스가 들어왔을 때만 `Primary` 색 2dp 테두리가 노드의 클립/모양 크기 안쪽을 따라 그려지며, 포인터로 눌러 포커스를 얻은 경우에는 포커스 테두리를 그리지 않습니다. 호버, 눌림, 포커스 테두리는 언제나 그 노드의 배경이 그려지는 면과 모양에 꼭 맞습니다. 면은 한 곳에서 한 번 정하고, 배경, 테두리, 그림자, 자르기도 같은 답을 씁니다. 그래서 `Padding` 뒤에 오는 배경이면 눌림도 그 배경 위에만 그려지고, 배경 밖의 여백은 클릭을 받지 않습니다. 모양을 말하지 않은 배경, 테두리, 그림자는 디자인 시스템이 그 위젯에 준 모서리를 따릅니다. 역할을 말한 컨테이너는 접근성에서 버튼이 아니라 그 역할로 읽힙니다 `[leader 승인] (darkpyonix leader, 2027-01-02, #1455)`. 지표 값은 디자인 시스템이 바꿀 수 있도록 Renderer 한 곳에 상수로 둡니다.
  - `Enabled`가 거짓이면 포커스, 클릭, 표시가 모두 꺼집니다.
- 호버와 눌림은 Host에 이벤트를 보내지 않습니다.

수용 기준.
1. 다섯 컨테이너 각각에서 마우스로 누르면 `Clicked`가 그 노드 id와 핸들러 id로 정확히 한 번 갑니다.
2. 포커스를 준 뒤 Enter와 Space는 각각 `Clicked`를 한 번 보냅니다.
3. 노드의 의미 정보 역할이 `Button`이고 클릭 동작이 있습니다.
4. `on_click`을 부르지 않은 컨테이너는 클릭 동작이 없고, 눌러도 `Clicked`가 가지 않습니다.
5. (Rust) 눌린 컨테이너의 클로저가 재조합을 거듭해도 매번 한 번씩 돕니다.

**최소 누름 영역**(이슈 #472). `Modifier::min_touch_target(dp)`(수정자 `MinTouchTarget`, 수정자 태그 38, 기본 꺼짐). 누르는 노드의 적중 영역을 그린 크기 둘레로 최소 그 크기까지 넓히고, 배치와 그림은 바꾸지 않습니다(Compose의 minimumInteractiveComponentSize와 같습니다). 수용 기준: 26x32dp 버튼에 `min_touch_target(44)`이면 그림 밖 9dp 지점 누르기가 그 버튼의 클릭이 되고 이웃 배치는 그대로입니다(fr55_min_touch_target_grows_the_hit_area_only).

**호버 모습**(이슈 #822, [leader, provisional, 2026-11-19]). `Modifier::hover_style(HoverStyle)`(수정자 `HoverStyle`, 끝에 더하는 새 수정자 태그). `HoverStyle { fill: Option<Paint>, fill_alpha: f32, border: Option<Paint>, content_alpha: f32 }`이고 빌더는 `HoverStyle::fill(paint, alpha)`, `.border(paint)`, `.content_alpha(a)`입니다. 누를 수 있는 모든 면(`OnClick` 컨테이너, `Clickable` 수정자 노드, toolkit `Button`)에 적용됩니다. 마우스를 올린 동안 상태 층은 `OnSurface` 8% 대신 `fill`을 `fill_alpha`로 덮고(`fill`이 없으면 기본 층 그대로), `border`가 있으면 노드의 `Border` 색이 그 색으로 바뀌었다가 마우스가 나가면 돌아오고, `content_alpha`(1.0이면 그대로)가 노드 전체의 알파에 곱해집니다. 이 수정자가 없는 면은 지금과 같습니다. toolkit `Button`도 이제 호버를 가지며, 이 수정자가 없으면 기본 `OnSurface` 8% 층입니다. 호버는 Host에 이벤트를 보내지 않습니다. 수용 기준: 호버한 픽셀이 준 색과 알파를 보이고(fr55_hover_style_fills_the_hovered_surface), 테두리 색이 호버 동안 바뀌었다 돌아오며(fr55_hover_style_swaps_the_border_colour), `content_alpha(0.88)`이 픽셀에서 재어지고(fr55_hover_style_content_alpha), 수정자 없는 면과 `Button`의 기본 호버가 기본 층입니다(fr55_button_has_the_default_hover).

**포커스 링**(이슈 #822, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `Modifier::focus_ring(paint, width_dp, offset_dp)`(수정자 `FocusRing`, 끝에 더하는 새 수정자 태그). 기본은 지금과 같이 `Primary` 2dp, 오프셋 0(노드 모양 안쪽)입니다. 오프셋이 양수이면 링이 노드 모양 밖으로 그만큼 떨어져, 모서리 반지름도 그만큼 커진 모양을 따라 그려지고(CSS `outline-offset`), 배치는 바뀌지 않습니다. 링은 지금과 같이 키보드나 프로그래밍 방식 포커스에서만 그려지고 포인터로 얻은 포커스에서는 그려지지 않습니다. toolkit `Button`도 누르는 컨테이너와 같은 규칙으로 키보드 포커스 링을 그립니다. 수용 기준: 키보드 포커스를 받은 `Button`에 링이 그려지고 포인터 포커스에는 없으며(fr55_button_draws_the_keyboard_focus_ring), 오프셋 2dp이면 링 픽셀이 경계 밖 2dp에 있고 색과 폭이 준 대로입니다(fr55_focus_ring_offset_and_colour).

### FR-61 `Row`와 `Column`의 교차축 내재 크기 맞춤 (`Agreed`, 이슈 #389)

요청한 쪽: Ember(워크스페이스 카드 줄, 칸 사이의 세로 구분선). 높이를 따로 정하지 않은 `Row` 안에 `Modifier::new().fill_max_height()`를 가진 자식을 두면, Compose의 `Row`는 교차축 상한이 무한대일 때 `fillMaxHeight`를 풀지 못하거나 바깥 창 높이를 채웁니다. 가장 키가 큰 형제의 높이에 맞춰 다른 자식이나 세로 `Divider`가 늘어나려면 `Row`가 교차축 내재 크기(`IntrinsicSize.Min`)로 재어져야 합니다.

- `RowScope`와 `ColumnScope`에 `.intrinsic_size(bool)`을 두고, `RowScope::equal_height(bool)`와 `ColumnScope::equal_width(bool)`를 같은 뜻의 별칭으로 둡니다. 참이면 그 노드에 `Collapsible(true)` 속성을 보냅니다(새 속성 번호를 쓰지 않고 `PropertyKind::Collapsible`을 `Row`와 `Column`에도 허용합니다).
- Renderer는 다음 두 경우 중 하나일 때 `Row`에 `Modifier.height(IntrinsicSize.Min)`을, `Column`에 `Modifier.width(IntrinsicSize.Min)`을 적용합니다:
  1. 노드의 `Collapsible` 속성이 참일 때.
  2. `Row` 자신이 높이를 정하지 않았고(`Height`, `Size`, `RequiredSize`, `FillMaxHeight`가 없음) 직접 자식 중 하나 이상이 `FillMaxHeight` 수정자를 가질 때(`Column`은 자신의 너비를 정하지 않았고 직접 자식 중 하나 이상이 `FillMaxWidth`를 가질 때).
- 내재 크기 수정자는 노드의 자체 수정자 사슬 안쪽(`chain` 뒤)에 붙어, `Row`나 `Column`에 준 바깥 여백과 크기 제약이 그대로 지켜집니다.

수용 기준.
1. 높이를 정하지 않은 `Row` 안에 줄 수가 다른 두 카드와 세로 구분선(`fill_max_height`)을 나란히 놓으면, 짧은 카드와 구분선의 그려진 높이가 긴 카드의 높이와 같습니다(`fr_61_row_children_with_fill_max_height_match_tallest_sibling`).
2. `Row().intrinsic_size(true)`(또는 `.equal_height(true)`)는 `Collapsible(true)` 속성을 내보내고, 기본 `Row()`는 이 속성을 내보내지 않습니다(`fr61_row_intrinsic_size_writes_collapsible_property`).

### FR-56 TextField가 노드의 채움, 테두리, 모양, 안쪽 여백을 따릅니다 (`Agreed`, 이슈 #376)

요청한 쪽: darkpyonix-ember#220. `TextField`는 노드의 `Background`, `Border`, `Shape`, `Padding`을 무시하고 디자인 시스템의 틀(채움, 선, 모서리, 안쪽 여백)을 늘 그렸습니다. 같은 일을 `Card`와 `Surface`는 `setsOwnBackground`로 이미 합니다.

- 노드가 `Background`를 가지면 시스템의 채움을 그리지 않고 그 채움을 씁니다. 시스템의 밑줄도 그리지 않습니다.
- 노드가 `Border` 또는 `BorderEach`를 가지면 시스템의 선과 밑줄을 그리지 않습니다. 포커스일 때 선이 바뀌는 시스템 규칙도 함께 꺼집니다. 포커스 표시가 필요하면 앱이 `Border`를 바꿔 보냅니다.
- 노드가 `Shape`, `ShapeRole`, `CornerEach`를 가지면 그 모양으로 자릅니다.
- 노드가 `Padding`, `PaddingEach`, `PaddingRole`을 가지면 시스템의 안쪽 여백을 더하지 않습니다(이중 여백 방지).
- 아무것도 말하지 않은 필드는 지금과 똑같이 시스템의 틀을 그립니다. 글자 크기와 글꼴 지정은 #374(`font`, `span_fonts`, `word_break` 빌더)입니다.

수용 기준.
1. `Background`를 준 필드의 빈 자리 픽셀이 그 색입니다.
2. `Border`와 `Background`를 준 필드의 가장자리 픽셀이 테두리 색이고 그 안쪽이 채움 색입니다.
3. 아무것도 주지 않은 필드는 채움이 시스템 색입니다.
4. `Shape`을 준 필드의 모서리 픽셀이 그 반지름 밖입니다.
5. **틀 없는 필드 `bare()`**(이슈 #519). 위 규칙은 노드가 무엇을 줄 때만 시스템의 틀을 끄므로, 바깥 상자(CSS 상자, Ember의 알약이나 카드)가 이미 틀을 그린 필드는 틀이 두 겹이 됩니다. `TextField`와 `Dropdown`(닫힌 선택 필드, FR-64)에 `bare()`가 있고, 속성 `Bare`(bool) 하나를 보냅니다. `bare`인 필드는 시스템의 채움, 선, 밑줄, 모서리 자르기, 안쪽 여백, 포커스 선을 그리지 않고 투명합니다. 글자, 자리표시 글자, 캐럿, 선택, IME는 그대로 Compose의 것입니다. 자리표시 글자는 첫 줄 기준선에 놓이고 가운데로 밀리거나 잘리지 않습니다. `bare`이면서 `Background`나 `Border`를 준 필드는 위 규칙대로 그 값을 그립니다. `bare()` 필드의 모든 픽셀이 글자를 빼면 부모의 색이고 높이가 글자 한 줄 높이와 같습니다(fr56_bare_field_draws_no_frame). `bare()` `Dropdown`도 같습니다(fr56_bare_dropdown_draws_no_frame).
6. **자리표시자 색과 캐럿 색**(이슈 #592, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `TextField!`에 자리표시자 색과 캐럿 색을 지정하는 `placeholder_color`와 `caret_color` 인자(`Paint`)가 있고, 각각 속성 `PlaceholderColor`(속성 태그 203)와 `CaretColor`(속성 태그 204)를 보냅니다. 설정하지 않으면 속성을 보내지 않고 디자인 시스템의 기본값(`theme.color(ColorRole.OnSurfaceVariant).copy(alpha = 0.55f)` 및 `frame.cursor`)을 유지합니다. 렌더러는 전달받은 `Paint`로 자리표시자 텍스트와 캐럿 브러시를 그립니다(`fr56_text_field_placeholder_and_caret_paint_round_trips`, `fr56_text_field_honors_placeholder_and_caret_colors`).
7. **한 줄 필드의 자리표시자는 한 줄**(이슈 #786, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 여러 줄이 아닌(`multiline` 꺼짐) `TextField`의 자리표시자는 필드보다 길면 한 줄에 머물고 줄임표로 끝납니다. 여러 줄 필드의 자리표시자는 지금처럼 줄을 바꿉니다. 새 속성이나 태그는 없습니다. 한 줄 필드의 기본 동작이 바뀝니다: 지금까지는 자리표시자가 줄을 바꿔 필드가 잘라내는 줄을 만들었습니다(`fr56_single_line_placeholder_ends_in_an_ellipsis`).
8. **틀 없는 여러 줄 필드는 자기 상자에서 잘립니다**(이슈 #789, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `bare()`이면서 `multiline`인 `TextField`는 `Shape`이나 `Clip` 수정자가 없어도 그리는 내용이 자기 사각형 밖으로 나가지 않습니다. 글자가 스크롤되어도 밀려난 줄의 조각이 필드 둘레의 여백에 그려지지 않습니다. 데스크톱에서는 Compose의 텍스트 필드가 이미 자기 경계 안에만 그리므로 Renderer에 따로 넣은 코드는 없습니다. 한 줄 `bare` 필드, 틀이 있는 필드, 모양을 준 필드는 지금과 같습니다. 새 속성이나 태그는 없습니다. 높이 40dp인 틀 없는 여러 줄 필드를 끝까지 스크롤해도 필드 사각형 밖의 모든 픽셀이 부모의 색입니다(`fr56_bare_multiline_field_clips_its_scrolled_text`).

### FR-57 Button과 Chip 라벨의 줄 수와 넘침 (`Agreed`, 이슈 #373)

요청한 쪽: darkpyonix-ember#220, #208. 한글 라벨을 가진 Button과 Chip이 폭 추정 없이 쓰이도록, 앱이 줄 수와 넘침 처리를 직접 말할 수 있어야 합니다.

- `ui::Button`과 `ui::Chip` 빌더에 `max_lines(u32)`와 `overflow(TextOverflow)`가 있습니다. 부르면 `MaxLines`와 `Overflow` 속성을 보내고, 부르지 않으면 지금까지처럼 아무것도 보내지 않습니다.
- Renderer의 Chip도 Button처럼 `MaxLines`와 `Overflow`를 읽습니다. 말하지 않은 라벨은 한 줄에 말줄임표입니다.
- `label_min_width`는 스키마에 속성이 없고(이슈의 `AttrKey::LabelMinWidth`는 존재하지 않습니다), 한 줄 기본값이 라벨을 음절 사이에서 끊는 일을 이미 막습니다. 속성을 새로 내는 일은 이 항목의 범위 밖이고, 필요한 사례가 나오면 별도 이슈로 다룹니다.

수용 기준.
1. Button과 Chip에 `max_lines`, `overflow`를 주면 같은 이름의 속성이 한 번씩 나가고, 주지 않으면 나가지 않습니다.
2. 폭이 좁은 Chip의 긴 한글 라벨은 기본이 한 줄이고, `MaxLines = 3`이면 더 큽니다.

### FR-58 앱 작성 API의 그림자, 오프셋, 글꼴, 단어 나눔 (`Agreed`, 이슈 #374, #375)

요청한 쪽: darkpyonix-ember#220. 와이어에 이미 있는 `Shadow`, `Offset` 수정자와 `Font`, `SpanFonts`, `WordBreak` 속성을 `compose_rust::ui` 빌더에서도 쓸 수 있어야 합니다.

- `ui::Shadow { x, y, blur, spread, paint }`, `Modifier::shadow(Shadow)`, `Modifier::shadows(iter)`, `Modifier::offset(x, y)`. `ui::Modifier`는 `Copy`이므로 그림자 층은 고정 개수(`MAX_SHADOWS = 4`)이고, 넘는 층은 무시합니다. 층은 더한 순서대로 아래에서 위로 그립니다(FR-42.3).
- 슬롯: 사슬에서 `Offset`과 `Shadow` 층이 `Shape`, `Background` 바깥에 오도록 수정자 슬롯 번호를 다시 매겼습니다(번호는 한 실행 안에서만 맞으면 됩니다). 줄어든 목록은 남은 층의 슬롯을 비웁니다. 그림자를 쓰지 않는 노드는 아무 기록도 늘지 않습니다.
- `Text::font(FontRefs)`, `Text::word_break(WordBreak)`, `TextField::font(FontRefs)`. 글꼴 목록은 역할이 `None`인 글에만 적용됩니다. 스팬이 이름 붙인 글꼴은 `TextSpans`의 글꼴 표로 `SpanFonts`에 실립니다. `TextField::word_break`는 Renderer의 TextField가 단어 나눔을 읽지 않으므로 만들지 않았습니다.

수용 기준.
1. 층이 둘인 `Modifier`는 `Shadow` 수정자 둘을 보내고, 층 수가 줄면 슬롯이 비워집니다.
2. 층 여섯을 주면 네 개만 나갑니다.
3. 그림자도 오프셋도 없는 노드는 둘 다 보내지 않습니다.
4. `Text`와 `TextField`는 준 글꼴과 `Text`의 `word_break`를 속성으로 보내고, 주지 않으면 보내지 않습니다.

**긴 토큰의 줄바꿈과 TextField의 단어 나눔**(이슈 #443, #444). `Text::overflow_wrap(OverflowWrap)`이 있습니다. `Normal`(기본)과 `Anywhere`입니다. `Anywhere`이면 한 줄에 들어가지 않는 긴 토큰(경로, URL, 붙여 쓴 영문)은 `word_break`가 `KeepAll`이어도 그 안에서 줄을 바꿉니다. 들어가는 토큰의 줄바꿈 규칙은 바뀌지 않습니다(CSS `overflow-wrap: anywhere`). `TextField`에도 `word_break(WordBreak)`와 `overflow_wrap(OverflowWrap)`이 있고, 입력한 글과 자리표시 글자 모두에 적용됩니다. 각각 속성 하나를 보내고, 부르지 않으면 보내지 않습니다. 수용 기준: 폭 120dp에서 `KeepAll`과 `Anywhere`인 글의 공백 없는 40자 토큰이 잘리지 않고 여러 줄로 그려지고, 한글 문장은 여전히 띄어쓰기에서만 줄을 바꿉니다(fr58_overflow_wrap_anywhere_breaks_long_tokens). `Anywhere` 없이 `KeepAll`인 글이 폭 120dp의 `Row`에서 `weight`를 받으면, 공백 없는 긴 토큰은 한 줄에 남아 그 안에서 줄을 바꾸지 않고, 그려지는 글의 폭은 부모의 경계가 남긴 120이며 그림은 그 경계에서 잘립니다 `[leader, 2026-12-04, 이슈 #1171]`. 같은 글의 측정 호출은 잘리지 않은 토큰 전체의 폭을 답하고, 그 토큰은 경계를 넘칩니다(CSS `overflow-wrap: normal`). 잘림은 가중치를 받은 `Row` 안에서 그려지는 `Text`에만 적용됩니다 `[leader, 2026-12-11, 이슈 #1107, #1171]`(fr58_without_overflow_wrap_a_keep_all_token_keeps_the_text_wide). `KeepAll`인 필드의 한글 자리표시 글자가 낱말 가운데에서 줄을 바꾸지 않습니다(fr58_text_field_word_break_applies_to_the_hint).

### FR-59 작은 진행 표시 고리의 획 굵기 (`Agreed`, 이슈 #377)

요청한 쪽: darkpyonix-ember#220. 14dp 고리가 디자인 시스템의 4dp 굵기로 그려져 목업의 12px 고리, 2px 획과 맞지 않았습니다.

- 원형 `ProgressIndicator`가 `Size`, `Width`, `Height` 수정자로 크기를 말하면(둘 다면 작은 쪽) 획 굵기는 `min(시스템 굵기, 지름 x 0.15)`입니다. 크기를 말하지 않았거나 큰 고리는 시스템의 굵기 그대로입니다.
- **`stroke_width` 속성은 만들지 않습니다.** 새 속성은 스키마 해시와 생성 파일을 바꾸는 일이고, 크기에 비례하는 굵기가 요청의 한 갈래(`thickness following the size`)를 채웁니다. 트랙과 표시 색은 이슈 #540에서 기존 속성(`Color`, `TrackColor`)을 사용하여 지원합니다.

수용 기준.
1. 지름 14dp, 시스템 굵기 4dp이면 획은 2.1dp입니다.
2. 크기를 말하지 않은 고리는 시스템 굵기입니다.
3. 80dp 고리는 시스템 굵기입니다.

### FR-63 `Canvas`의 기준 좌표계(`view_box`)와 비율 좌표 그리기 (`Agreed`, 이슈 #388)

요청한 쪽: Ember(사용량 게이지, 스트라이프 배경, 스파크라인 차트처럼 `fill_max_width` 컨테이너 크기에 맞춰 늘어나는 `Canvas` 그림). `DrawList`의 명령은 고정 dp 좌표만 받아, 컨테이너 폭을 컴파일 시점에 알 수 없는 화면에서 왼쪽 구석에만 그려지거나 폭을 어림잡아 넘치게 그려야 했습니다.

- `DrawListBuilder`와 `CanvasScope`에 `.view_box(width: f32, height: f32)`와 `.fractional()`(`.view_box(1.0, 1.0)`의 별칭)을 둡니다.
- `view_box(w, h)`가 지정되면 `Canvas` 노드에 `Min(w)`와 `Max(h)` 속성을 보냅니다(새 속성 태그를 쓰지 않고 `PropertyKind::Min`과 `PropertyKind::Max`를 `WidgetKind::Canvas`에도 허용합니다). 지정하지 않은 `Canvas`는 두 속성을 내보내지 않고 지금처럼 명령 좌표를 dp로 해석합니다.
- Renderer의 `HostCanvas`는 `Min(view_w)`와 `Max(view_h)`가 모두 양수일 때:
  - 가로 좌표(`x`, `x1`, `x2`, `width`, `centerX`)에 `size.width / view_w`를 곱해 픽셀 위치로 바꿉니다.
  - 세로 좌표(`y`, `y1`, `y2`, `height`, `centerY`)에 `size.height / view_h`를 곱해 픽셀 위치로 바꿉니다.
  - 반지름(`radius`)에 `min(size.width / view_w, size.height / view_h)`를 곱합니다.
  - 선 두께(`strokeWidth`)는 캔버스 가로세로 비율이 달라도 찌그러지지 않도록 기존대로 dp(`strokeWidth.dp.toPx()`)로 그립니다.

수용 기준.
1. `DrawList::builder().fractional().rect(paint, 0.0, 0.0, 0.5, 1.0, 0.0).build()`를 80dp와 160dp 폭의 두 `Canvas`에 그리면 각각 왼쪽 절반(40dp, 80dp)만 채워집니다(`fr_63_fractional_canvas_scales_commands_to_each_container_width`).
2. `view_box(100.0, 50.0)` 또는 `fractional()`을 쓴 `Canvas`는 `Min`과 `Max` 속성을 내보내고, 기본 `Canvas`는 내보내지 않습니다(`fr63_canvas_view_box_writes_min_and_max_properties`).

### FR-60 모서리별 반지름과 컨테이너 자르기 (`Agreed`, 이슈 #392)

요청한 쪽: darkpyonix-ember#220. 한 컨테이너 안의 이어진 행(사이드바 목록의 위끝·아래끝 행, 팝오버의 위·아래 줄)은 일부 모서리만 둥글고 나머지는 직각이어야 하며, 컨테이너의 자식이 그 모서리와 테두리 안쪽으로 잘려야 합니다.

- `Modifier::corner_radii([top_start, top_end, bottom_end, bottom_start])`를 추가합니다. 와이어에는 이미 있는 `Modifier::Shape { top_start, top_end, bottom_end, bottom_start }`(FR-13.3)로 내려가며, `corner_radius` 및 `shape_role`과 같은 모양 슬롯을 공유합니다.
- `Modifier::clip(bool)`을 추가합니다. 와이어에는 이미 있는 `Modifier::Clip { enabled }`로 내려가며, `Clip(true)`는 노드가 가진 모서리(`CornerEach` 또는 `Shape`/`ShapeRole`)가 있으면 그 모양으로, 없으면 직사각형으로 자릅니다.
- `Card`와 `Surface`가 자체 `Background`를 가질 때도(`setsOwnBackground`), 컨테이너의 모양으로 자르고 시스템이 정한 테두리와 안쪽 여백을 유지합니다(시스템의 채움만 건너뜁니다).

수용 기준.
1. `Modifier::corner_radii([8.0, 8.0, 0.0, 0.0])`는 네 모서리 값이 그대로 담긴 `Shape` 수정자 한 건을 보내고, `Modifier::clip(true)`는 `Clip(true)` 수정자 한 건을 보냅니다.
2. `Shape`과 `Clip(true)`(또는 `Shape` 단독)가 붙은 컨테이너 안에서 밖으로 넘치는 자식이 둥근 모서리에서 잘리고, 자체 `Background`를 준 `Card`에서도 둥근 모서리 바깥 픽셀이 잘립니다.

**한 변 테두리**(이슈 #464). `ui::Modifier`에 `border_each(top, right, bottom, left)`(각 변의 `(폭, Paint)`)와 `border_side(Side, width, paint)`가 있습니다. 기존 `BorderEach` 수정자를 씁니다(와이어 변경 없음). 한 변만 준 노드는 나머지 변의 폭이 0입니다. 같은 행의 카드들이 가장 큰 높이를 나누는 것은 FR-61의 `Row::equal_height(true)`입니다. 수용 기준: `border_side(Side::Start, 1.0, …)`인 노드의 왼쪽 1dp만 그 색이고 나머지 가장자리는 배경색입니다(fr60_border_side_draws_one_side).

**모양을 따르는 덮개**(이슈 #431). `Modifier::overlay(Paint)`(수정자 `Overlay`, 수정자 태그 39): 노드의 그려진 경계와 모양(`Shape`, `CornerEach`, `CornerCurve`)을 그대로 따라 그 위에 칠을 덮습니다. 크기를 바꾸지 않습니다. 수용 기준: 반지름 12인 둥근 노드에 덮은 칠이 모서리 밖을 칠하지 않고, 내용 크기 노드를 늘리지 않습니다(fr60_overlay_follows_bounds_and_shape).

**점선 테두리**(이슈 #817, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). `Modifier::border_dashed(width_dp: f32, paint: impl Into<Paint>, dash_dp: f32, gap_dp: f32)`: 기존 `Border(width_dp, paint)` 수정자에 더해 `BorderDash { dash_dp: f32, gap_dp: f32 }`(수정자 태그 42, 첫 64비트 워드에 `dash_dp`와 `gap_dp` 두 `f32` 패킹)를 보냅니다. 실선 테두리(`border`, `border_each`, `border_side`)만 쓴 노드는 `BorderDash`를 보내지 않습니다. 렌더러는 `Border`와 함께 양수인 `BorderDash`가 있으면 노드의 모양(`Shape`, `CornerEach`, `CornerCurve`) 외곽선을 따라 `PathEffect.dashPathEffect([dash_px, gap_px], 0f)`로 점선 스트로크를 그리고, `dash_dp <= 0` 또는 `gap_dp <= 0`이면 실선 테두리로 그립니다. 수용 기준: `border_dashed(1.5, paint, 4.0, 4.0)`인 둥근 상자는 `Border`와 `BorderDash(4.0, 4.0)`를 보내고, 테두리 경로에 채워진 구간과 배경색 그대로인 빈 구간이 번갈아 나타나며, 실선 `border`를 다시 부르면 `BorderDash` 슬롯이 비워집니다(`fr60_border_dashed_round_trips_and_clears_when_replaced_by_solid`, `fr60_border_dashed_draws_alternating_stroke_and_gaps`).

### FR-65 노드 포커스 요청과 TextField 조합 상태 알림 (`Agreed`, 이슈 #410)

요청한 쪽: dioxus-compose(HTML 마운트된 요소의 `focus()`, `blur()`와 `TextField`의 `oncompositionstart`, `oncompositionend`). Host가 특정 노드에 키보드 포커스를 요청하거나 현재 포커스를 거두고, `TextField`에서도 `CodeEditor`(FR-38.9)와 같은 조합 상태 이벤트를 받을 수 있어야 합니다.

- **`Mutation::RequestFocus { node_id: u32 }`** (태그 25, 8바이트 고정 레코드: `tag=25, len=8, node_id: u32`).
  - `node_id != 0`이면 Renderer는 그 노드에 `FocusRequester.requestFocus()`로 키보드 포커스를 옮깁니다. `TextField`, `Button`, `CodeEditor`뿐 아니라 컨테이너(`Box`, `Row`, `Column` 등)에도 포커스를 줄 수 있습니다. 존재하지 않는 `node_id`는 `TableError.UNKNOWN_NODE`(`ProtocolError`)로 보고하고 프로세스를 죽이지 않습니다.
  - `node_id == 0`이면 Renderer는 `FocusManager.clearFocus()`로 현재 창의 포커스를 거둡니다.
  - `runtime::Batch::request_focus(&mut self, node_id: u32)`가 이 명령을 배치에 기록합니다.
- **`TextField`의 `PropertyKind::OnCompositionChange`** (태그 133).
  - 이미 `CodeEditor`에 있는 `PropertyKind::OnCompositionChange`(태그 133)와 `HostEvent::CompositionChanged { composing: bool }`(태그 38)를 `WidgetKind::TextField`에도 허용합니다.
  - `TextField`의 `TextFieldValue.composition`이 `null`에서 범위 값으로 바뀌면 `CompositionChanged(composing = true)`를, 범위 값에서 `null`로 확정되거나 취소되면 `CompositionChanged(composing = false)`를 한 번 보냅니다. `OnCompositionChange` 핸들러를 등록하지 않은 `TextField`는 아무 이벤트도 보내지 않습니다.
  - `ui::TextFieldScope::on_composition_change(impl FnMut(bool) + 'static)`와 `writer::event_property`의 `"compositionchange" | "oncompositionchange"` 매핑을 제공합니다.

수용 기준.
1. `Mutation::RequestFocus { node_id }`가 배치로 인코딩·디코딩되고, Renderer에 두 개의 `TextField`(또는 포커스 가능 노드)가 있을 때 `RequestFocus(b)`를 적용하면 포커스가 `b`로 옮겨가며 `RequestFocus(0)`을 적용하면 포커스가 해제됩니다(`fr65_request_focus_moves_and_clears_focus`).
2. 존재하지 않는 노드에 대한 `RequestFocus`는 `UNKNOWN_NODE` 오류로 보고되고 죽지 않습니다(`fr65_request_focus_unknown_node_reports_error`).
3. `OnCompositionChange` 핸들러가 붙은 `TextField`에서 조합 범위가 생기면 `CompositionChanged(true)`가, 조합이 끝나면 `CompositionChanged(false)`가 그 핸들러 id로 전달됩니다(`fr65_text_field_reports_composition_changes`).
4. **`ui`에서의 포커스 요청**(이슈 #476). `ui` 위젯 스코프에 `.focus_handle(&FocusHandle)`이 있고, `FocusHandle::request()`가 다음 배치에 그 노드의 `RequestFocus`를 한 번 기록합니다. Dialog나 Sheet가 아닌 오버레이(서랍, 팝업 메뉴)를 연 앱이, 열 때 오버레이 컨테이너에 포커스를 주고 Esc로 닫을 때 연 컨트롤로 되돌리는 데 씁니다. 와이어 변경은 없습니다(`fr65_ui_focus_handle_requests_focus_for_its_node`).
5. **누를 수 있는 컨테이너의 포커스**(이슈 #473). `OnClick`이나 `Clickable`을 가진 컨테이너에 대한 `RequestFocus`는 자식이 아니라 그 컨테이너 자신에게 포커스를 줍니다. 눈에 보이는 동작 변경입니다. 전에는 요청이 컨테이너의 클릭 대상 뒤에 붙어 자식 쪽으로 포커스를 옮겼습니다(fr71_focus_action_reaches_a_pressable_container_and_a_text_field).

### FR-83 글꼴 기능 설정: 탭 숫자와 OpenType 기능 (`Draft`, 이슈 #306,)

요청한 쪽: dioxus-compose와 Ember. KPI, 표, 타이머의 숫자는 자릿수마다 폭이 같아야 값이 바뀔 때 글자가 흔들리지 않습니다. 지금 스키마에는 글꼴 기능을 말할 방법이 없습니다.

FR-40(HTML 텍스트 속성)은 역할이 `None`인 글만 다루고, FR-58은 이미 있는 와이어를 빌더로 여는 항목입니다. 이 기능은 역할이 있는 글에도 필요하므로 따로 둡니다.

- **Rust API.** `ui::FontFeature { tag: [u8; 4], value: u32 }`와 `const fn FontFeature::new(tag: &[u8; 4], value: u32)`가 있고, 자주 쓰는 값은 상수로 둡니다(`FontFeature::TABULAR_NUMS` = `tnum 1`). `Text::font_feature_settings(&[FontFeature])`와 `TextField::font_feature_settings(&[FontFeature])`가 목록을 받습니다. 이름은 Compose의 `TextStyle.fontFeatureSettings`를 따릅니다(PR-7). 태그를 `&str`이 아니라 4바이트 배열로 받는 것은 길이가 틀린 태그를 컴파일 시점에 막기 위해서입니다.
- **와이어.** 새 속성 `FontFeatureSettings`, 속성 태그 192, blob입니다. 레코드는 8바이트 고정(`tag: [u8; 4]@0`, `value: u32@4`)이고 최대 16개입니다. 같은 태그가 두 번 오면 뒤의 것이 이깁니다(CSS `font-feature-settings`와 같습니다). 빈 목록은 속성을 지우는 것과 같습니다. 부르지 않은 노드는 이 속성을 보내지 않으며, 그런 트리의 와이어는 지금과 한 바이트도 다르지 않습니다. 스키마 해시가 움직입니다.
- **역할이 있는 글에도 적용합니다.** 23.2가 막는 것은 역할을 가진 글의 **글꼴 선택**을 노드마다 바꾸는 것입니다. 탭 숫자는 글꼴을 바꾸지 않고, 그 글꼴이 가진 숫자 모양 중 하나를 고르는 것입니다. 숫자가 흔들리지 않아야 한다는 것은 디자인 시스템이 아니라 그 화면(타이머, 표)의 의미이므로 앱이 정합니다.
- **Renderer.** 공유 인터프리터(`renderer/desktop/src/renderer/`, iOS와 Android가 같은 파일을 씁니다) 한 곳에서 처리하므로 데스크톱 세 OS, iOS, Android, Web이 같은 코드입니다.
  - `NodeTable`의 허용 목록에 `FontFeatureSettings`를 `Text`와 `TextField`로 더합니다.
  - `TextResolution.kt`의 `textInput()`이 blob을 읽어 Compose 문법 문자열(`tnum 1, liga 0`)로 바꿉니다. 태그에 따옴표를 붙이지 않습니다. Skia의 기능 해석기는 정확히 네 글자가 아닌 태그를 버리므로 따옴표를 붙인 형식은 아무 기능도 켜지 않습니다. 문자열은 속성이 바뀔 때 한 번 만들고 노드에 둡니다. 프레임마다 만들지 않으므로 정상 상태 할당이 없습니다.
  - 해석된 `TextStyle`에 `fontFeatureSettings`로 넣습니다. 역할의 스타일이 이미 기능 문자열을 가지고 있으면 그 뒤에 이어 붙이므로, 같은 태그는 노드의 값이 이깁니다(HarfBuzz와 Minikin 모두 뒤의 기능이 앞의 것을 덮습니다). `TextField`는 입력한 글과 자리표시 글자 모두에 적용합니다(`HostTextField.kt`).
  - Compose API는 안정 API인 `TextStyle(fontFeatureSettings = …)`뿐입니다. Android는 `Paint.setFontFeatureSettings`로, skiko 플랫폼(데스크톱, iOS, Web)은 Skia 문단의 기능 목록으로 내려갑니다. 렌더러별 분기가 없습니다.
  - 글꼴에 그 기능이 없으면 아무 일도 일어나지 않고 오류도 아닙니다(브라우저와 같습니다). 일곱 디자인 시스템의 기본 글꼴(SF Pro, Segoe UI, Roboto, Cantarell, Noto Sans 등)이 `tnum`을 갖는지는 수용 기준 7에서 기록합니다.
- **오류.** blob 길이가 8의 배수가 아니거나, 레코드가 16개를 넘거나, 태그 바이트가 출력 가능한 ASCII(0x20-0x7E)가 아니면 `ProtocolError`이고 프로세스는 죽지 않으며, 그 글은 기능 없이 그려집니다.
- **스팬 단위 기능은 이 항목에 들어 있지 않습니다.** CSS는 `font-feature-settings`를 요소마다 주므로, HTML 경로의 한 문단 안 `<span>`만 탭 숫자인 경우가 있습니다. 이것은 `Spans` 옆의 곁 표(`SpanFonts`처럼)와 속성 하나가 더 필요하며, 이슈 #702(FR-88)에서 다룹니다(리더 결정, 2026-11-13).
- **호스트 텍스트 측정(이슈 #708).** 호스트에서 `tnum` 등 글꼴 기능이 지정된 텍스트를 측정할 때도 렌더러가 그릴 때와 같은 폭을 얻을 수 있도록, `MeasureText` 요청 레코드에 글꼴 기능 목록을 싣습니다.
  - `MeasureText` 요청 레코드에 `font_features: (offset, count)`를 둡니다(`font_features_offset@72 u32`, `font_features_count@76 u32`). 이 칸을 더한 PR #788(`b7482f5f`)에서 레코드는 80바이트였습니다. 그 뒤 FR-88의 PR #837(`bd540758`, 이슈 #823)이 `span_features`를 80과 84에 더해 레코드는 88바이트가 되었습니다. 지금은 100바이트입니다(FR-40.10)([leader, 2026-11-21]).
  - 페이로드 영역에 8바이트 고정 레코드(`tag: [u8; 4]`, `value: u32`) 목록을 싣고, 렌더러의 `Measurement.kt`는 `textInput`에서 이를 읽어 `TextInput.fontFeatures`로 전달합니다.
  - `TextStyle`에 `font_features: Vec<FontFeature>`를 둘 수 있으며, 기본값은 빈 목록입니다. 기능이 없는 텍스트는 빈 목록(count = 0)으로 보내며 기존과 동일하게 측정됩니다.
  - 오류: 태그 바이트가 출력 가능한 ASCII(0x20-0x7E)가 아니거나 16개를 넘으면 해당 레코드의 상태는 `STATUS_MALFORMED`입니다.

수용 기준.
1. `font_feature_settings(&[FontFeature::TABULAR_NUMS])`인 `Text`는 `FontFeatureSettings` 속성 하나를 보내고, 부르지 않은 `Text`는 보내지 않습니다(`fr83_font_feature_settings_writes_one_property_only_when_set`).
2. 레코드 세 개짜리 목록이 체크인된 프로토콜 벡터에서 Rust와 Kotlin 양쪽으로 같은 바이트로 왕복합니다(`fr83_font_feature_settings_round_trips`).
3. `tnum`을 가진 테스트 글꼴 에셋으로 그린 `"1111"`과 `"0000"`의 폭이 `tnum 1`이면 같고, 기능이 없으면 다릅니다(`fr83_tabular_numerals_equalise_digit_widths`).
4. 역할이 `Body`인 글에 `tnum 1`을 주면 역할의 글꼴, 크기, 굵기는 그대로이고 숫자 폭만 같아집니다(`fr83_role_text_keeps_its_role_and_takes_features`).
5. `TextField`의 입력한 숫자에도 같은 기준 3이 성립합니다(`fr83_text_field_applies_font_features`).
6. 길이가 8의 배수가 아닌 blob과 출력 불가능한 태그는 `ProtocolError`를 보내고 프로세스가 죽지 않으며 글은 그려집니다(`fr83_malformed_font_features_are_a_protocol_error`).
7. 일곱 디자인 시스템의 기본 글꼴에서 `tnum`이 숫자 폭을 같게 하는지 플랫폼마다 기록합니다. 없는 글꼴은 그렇다고 적습니다. 이 항목은 앱을 실행해 확인하는 수동 확인입니다.
8. 기능을 준 `Text`의 값만 바뀌는 프레임에서 Host와 Renderer 모두 정상 상태 할당이 없습니다(`fr83_font_features_do_not_allocate_in_steady_state`).
9. `tnum 1` 기능을 준 숫자 문자열(`"1111"`, `"0000"`)을 `MeasureRequests::text`로 측정한 폭과 `Text` 노드로 그린 너비가 비트 단위로 같고, `tnum` 유무에 따른 측정 너비의 변화가 렌더러의 실제 그리기 폭 변화와 일치합니다(`fr83_measured_font_features_match_drawn_text`).
10. `MeasureRequests::text`에 `font_features`가 전달되면 `font_features_offset@72`와 `font_features_count@76`에 인코딩되어 페이로드의 기능 레코드와 왕복합니다(`fr83_measure_record_carries_font_features`).
- `CodeEditor`도 `FontFeatureSettings`를 받습니다 `[leader, 2026-11-25, 이슈 #1078]`. `NodeTable`의 허용 목록에 `CodeEditor`를 더하고, 편집기 본문의 글자에만 적용합니다(줄 번호 여백은 디자인 시스템의 기능 그대로). 와이어와 레코드는 `Text`와 같습니다. 코딩 글꼴이 기본으로 켜는 합자(`liga`, `calt`)를 끄는 데 씁니다. 수용 기준: `liga 0`, `calt 0`을 받은 `CodeEditor`는 JetBrains Mono에서 `->`를 두 글리프, 두 칸으로 그리고 캐럿이 그 사이에 멈출 수 있습니다. 설정이 없으면 지금과 같습니다(렌더러 테스트 `fr83_code_editor_*`; 글리프는 앱에서 확인합니다).

### FR-84 레이아웃 제약 수정자: 크기 범위(`sizeIn`)와 종횡비(`aspectRatio`) (`Done`, 이슈 #603)

요청한 쪽: 계산기 샘플(#587, #2) 및 Ember 시트 최대 높이 제약(#212, FR-L32). 고정 크기(`width`, `height`, `size`)나 채움(`fill_max_width`, `fill_max_height`) 외에 상한, 하한 경계나 고정 종횡비를 Compose 렌더러에 직접 전달할 수 없어, 창 크기 계산을 호스트에서 수동으로 어림잡거나 창 크기 클래스 변화에 의존해야 했습니다.

#### 84.1 규칙

1. **`Modifier::size_in(min_w, max_w, min_h, max_h)`**: 최소 및 최대 폭, 높이를 dp 단위로 제약합니다. 제약하지 않는 경계는 `f32::NAN`으로 전달하며, 이는 Compose의 `Dp.Unspecified`와 같습니다. 편의 메서드로 `width_in(min, max)`, `height_in(min, max)`, `max_width(max)`, `max_height(max)`, `min_width(min)`, `min_height(min)`을 제공합니다.
2. **`Modifier::aspect_ratio(ratio)`**: 가로/세로 비율(width / height)을 지정합니다. 선택적으로 `aspect_ratio_match_height(ratio, match_height_constraints_first)`를 통해 세로 제약을 우선 적용할 수 있습니다. 0 이하이거나 NaN인 비율은 렌더러에서 무시됩니다.
3. **와이어 인코딩**:
   - `SizeIn` 수정자 태그 36. 첫 번째 워드에 `(min_width, max_width)`, 두 번째 워드에 `(min_height, max_height)`를 32비트 부동소수점 둘씩 묶어 2워드(16바이트)로 전송합니다.
   - `AspectRatio` 수정자 태그 37. 첫 번째 워드에 `ratio` 부동소수점, 두 번째 워드에 `match_height_constraints_first` 플래그(0 또는 1)를 담아 2워드로 전송합니다.
4. **렌더러 해석**:
   - 렌더러의 `ModifierChain`은 `SizeIn`을 Compose `androidx.compose.foundation.layout.sizeIn`으로 변환하며, `NaN`인 경계는 `Dp.Unspecified`로 전달합니다.
   - `AspectRatio`는 `androidx.compose.foundation.layout.aspectRatio`로 변환합니다.

#### 84.2 수용 기준

1. `SizeIn` 및 `AspectRatio` 수정자가 호스트에서 인코딩되고 렌더러에서 같은 값으로 디코딩됩니다 (`fr84_size_in_and_aspect_ratio_round_trip`).
2. `Modifier.width_in`, `Modifier.height_in`, `Modifier.size_in` 메서드가 올바른 경계 바이트를 생성합니다 (`fr84_modifier_size_in_builder_bounds`).
3. `Modifier.aspect_ratio` 메서드가 비율과 플래그를 올바르게 전달합니다 (`fr84_modifier_aspect_ratio_builder`).
4. 렌더러 단위 테스트에서 `SizeIn`과 `AspectRatio`가 포함된 체인이 올바른 Compose 수치로 배치됩니다 (`fr84_size_in_and_aspect_ratio_applied`).

### FR-88 스팬 단위 글꼴 기능: 한 문단 안에서 특정 구간에만 OpenType 기능 적용 (`Agreed`, 이슈 #702, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

요청한 쪽: dioxus-compose와 HTML 텍스트 렌더링. FR-83은 `Text`와 `TextField` 노드 전체에 적용되는 하나의 OpenType 기능 목록(`FontFeatureSettings`, 속성 192)을 제공합니다. 그러나 CSS는 `font-feature-settings`를 요소별로 지정할 수 있으므로, HTML 경로의 한 문단 안 특정 `<span>`만 탭 숫자로 설정하고 나머지는 비례 숫자로 남겨두는 등의 처리가 필요합니다.

- **Rust API.**
  - `TextSpans::new_with_features(spans: impl IntoIterator<Item = (TextSpan, impl AsRef<[FontFeature]>)>)`는 스팬마다 기능 목록을 받습니다. 빈 목록은 그 스팬에 기능이 없다는 뜻이고 표에 항목을 만들지 않습니다.
  - `spans::encode_feature_table(&[(스팬 인덱스, Vec<FontFeature>)])`는 곁 표 blob을 만들고(기능이 있는 스팬이 하나도 없으면 `None`), `TextSpans::with_feature_table(table)`은 이미 만든 표를 받습니다. `SpanFonts`와 함께 쓰려면 `new_with_fonts(..).with_feature_table(..)`로 잇습니다.
  - `TextSpans::feature_table()`은 blob을, `TextSpans::span_features() -> Vec<(u32, Vec<FontFeature>)>`는 디코딩한 값을 돌려줍니다. 아래 와이어 규칙을 어긴 표는 통째로 빈 목록으로 읽힙니다.
  - `Text` 위젯은 `feature_table()`이 비어 있지 않을 때만 `SpanFontFeatures` 속성을 속성 목록에 넣습니다. 기능을 지정한 스팬이 없는 `Text`는 이 속성의 레코드를 하나도 보내지 않습니다(값을 지우는 레코드도 보내지 않습니다). 표가 있다가 없어지면 지우는 레코드를 한 번 보내고, 같은 표는 다시 보내지 않습니다.
  - 표는 `TextSpans`가 가진 `Rc<[u8]>`를 그대로 공유해 보내므로, 같은 `TextSpans`를 다시 그리는 프레임은 표 때문에 할당하지 않습니다.
- **와이어.** 새 속성 `SpanFontFeatures`, 속성 태그 209, blob입니다. `SpanFonts`(속성 116)와 같은 곁 표(side table) 구조입니다. 스팬 레코드는 36바이트 그대로입니다.
  - 맨 앞에 항목 개수(`u32`, 4바이트)가 옵니다.
  - 이어서 항목마다 12바이트 레코드(`span_index@0 u32`, `offset@4 u32`, `count@8 u32`)가 옵니다. 정수는 모두 리틀 엔디언입니다.
  - `offset`은 blob의 시작에서 센 바이트 위치이고, 거기에 그 스팬의 기능이 8바이트 고정 레코드(`tag: [u8; 4]@0`, `value: u32@4`, FR-83의 레코드와 같습니다) `count`개로 놓입니다. 스팬당 최대 16개입니다.
  - `offset`은 4의 배수이고, 항목들이 끝난 자리(`4 + 12 × 항목 개수`) 이후이며, `offset + 8 × count`는 blob 길이를 넘지 않습니다. 따라서 blob 전체가 4바이트 정렬을 유지합니다.
  - 한 스팬은 표에 한 번만 나옵니다. `span_index`는 그 글의 `Spans` 목록 안 인덱스(0부터)이고 스팬 개수보다 작습니다.
  - 길이가 0인 blob은 항목이 없는 표입니다.
- **역할 및 노드 수준 기능과의 조합.**
  - `SpanFonts`와 달리, 글꼴 기능은 글꼴 변경이 아니라 글꼴이 가진 글리프 변형 선택이므로 글의 `TypeRole`과 스팬의 `type_role` 유무와 관계없이 적용됩니다.
  - 스팬에 기능이 있으면 그 스팬의 `SpanStyle.fontFeatureSettings`는 `appendFontFeatures(노드 기능, 스팬 기능)`, 곧 노드의 목록 뒤에 스팬의 목록을 이은 문자열입니다. Compose에서 스팬의 `fontFeatureSettings`는 문단의 것을 대신하므로, 이렇게 이어야 노드의 기능도 그 스팬에 남습니다. 같은 태그가 겹치면 뒤에 오는 스팬의 값이 이깁니다.
  - 스팬에 기능이 없으면 그 스팬의 `SpanStyle.fontFeatureSettings`는 `null`이고, 노드의 `TextStyle` 기능을 그대로 물려받습니다.
- **Renderer.**
  - `NodeTable`의 `Text` 허용 속성 목록에 `SpanFontFeatures`를 추가합니다. `Text`가 아닌 위젯에 오면 다른 미지원 속성과 같이 `UNSUPPORTED_PROPERTY`입니다.
  - `NodeTable`은 `SpanFontFeatures`가 바뀔 때 `spanFontFeatureSettings`(생성 코드 `SpanFontFeatureRecords.decodeBlob`과 FR-83의 `fontFeatureSettings`)로 한 번 파싱해 `Map<Int, String>`을 `node.spanFontFeatures`에 둡니다. `Node.textInput()`은 그 맵을 그대로 읽고 blob을 다시 읽지 않으므로, 프레임마다 파싱하지 않고 정상 상태 할당이 없습니다.
  - `TextResolution.kt`의 `resolveText`는 각 스팬의 `SpanStyle`을 만들 때 그 스팬의 기능 문자열을 위 조합 규칙대로 넣습니다.
- **오류.** 아래 어느 것이든 `ProtocolError`(코드 `TableError.INVALID_FONT_FEATURES`, 24)이고 프로세스는 죽지 않습니다. 표는 통째로 버려지고(일부 스팬만 적용하지 않습니다), 그 글은 스팬 기능 없이 그려집니다. 글과 스팬(`Spans`)과 노드 수준 기능(`FontFeatureSettings`)은 그대로 그려집니다. 잘못된 표 하나에 보고는 한 번이고, 같은 표로 다시 그려도 다시 보고하지 않습니다. 올바른 표가 다시 오면 적용됩니다.
  - blob이 4바이트보다 짧거나, 항목 개수만큼의 항목이 blob에 들어가지 않습니다.
  - `offset`이 4의 배수가 아니거나, 항목 영역 안을 가리키거나, 기능 레코드가 blob 끝을 넘습니다.
  - 한 스팬의 기능이 16개를 넘습니다.
  - 태그 바이트가 출력 가능한 ASCII(0x20-0x7E)가 아닙니다.
  - 같은 `span_index`가 두 번 나옵니다.
  - `span_index`가 그 글의 스팬 개수 이상입니다(`Spans`가 없는 글도 포함). 이것은 표와 `Spans`가 모두 도착한 뒤, 글을 그릴 때 확인합니다.

수용 기준.
1. `TextSpans::new_with_features`로 만든 스팬 목록이 위 와이어 규칙의 blob으로 바이트 단위까지 인코딩되고, Rust에서 같은 값으로 디코딩되며, 체크인된 프로토콜 벡터(텍스트 노드 24)의 같은 바이트를 Kotlin이 같은 값으로 디코딩합니다 (Rust `fr88_span_font_feature_table_is_a_count_entries_and_records`, `fr88_span_font_features_encode_decode_round_trip`, Kotlin `ProtocolVectorsTest.fr88_span_font_features_encode_decode_round_trip`, `fr88_span_font_feature_table_decodes_by_its_layout`).
2. 가운데 스팬에만 `tnum 1`을 지정한 글에서, 그 스팬의 숫자(`"1111"`, `"0000"`)는 고정 폭으로 그려지고, 앞뒤의 기능이 없는 스팬의 숫자는 원래의 비례 폭을 유지하며, `fontFeatureSettings`는 그 스팬의 `SpanStyle`에만 있습니다 (`fr88_span_font_features_tabular_numerals_on_span_only`).
3. `TypeRole`이 있는 글의 스팬과 `type_role`이 있는 스팬에도 `SpanFontFeatures`가 적용되어, 역할의 글꼴과 크기를 유지하면서 기능이 켜지고, 오류가 보고되지 않습니다 (`fr88_span_font_features_applied_to_role_spans`).
4. 노드 수준의 `FontFeatureSettings`와 스팬의 `SpanFontFeatures`가 함께 있을 때: 같은 태그는 스팬의 값이 이기고(노드 `tnum 1`, 스팬 `tnum 0`이면 그 스팬은 비례 폭), 다른 태그를 지정한 스팬에는 노드의 기능이 남고, 기능이 없는 스팬은 노드의 기능을 물려받습니다 (`fr88_span_font_features_override_node_features`).
5. 위 "오류"의 각 경우가 글마다 `ProtocolError` 하나를 내고, 프로세스가 중단되지 않으며, 글과 스팬은 스팬 기능 없이 그려지고, 옆의 올바른 글은 영향을 받지 않고, 다시 그려도 보고가 늘지 않으며, 올바른 표를 다시 보내면 적용됩니다 (`fr88_malformed_span_font_features_handled_gracefully`, Rust `fr88_a_malformed_table_reads_back_as_no_features`).
6. 기능을 지정한 스팬이 없는 `Text`(스팬이 없는 글, 스팬만 있는 글, 빈 기능 목록만 준 글)는 `SpanFontFeatures` 레코드를 하나도 보내지 않습니다. 표가 없어지면 속성이 지워지고 스팬 기능도 사라지며, 같은 표는 다시 보내지 않습니다 (Rust `fr88_span_font_features_writes_one_property_only_when_set`, `fr88_span_font_features_clear_and_are_not_resent`, `fr88_runs_without_features_make_no_table`, Kotlin `fr88_span_font_features_are_cleared_with_the_property`).
7. 정상 상태 할당: 글자만 바뀌는 프레임에서 스팬 기능이 있는 글은 없는 글과 같은 횟수만 할당하고(Host), 렌더러는 표가 도착했을 때 만든 맵을 그대로 읽습니다 (Rust와 Kotlin의 `fr88_span_font_features_do_not_allocate_in_steady_state`).
8. [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md) **측정도 런의 기능으로(#823).** 측정 요청(`MeasureText`)은 `SpanFontFeatures`와 같은 런 기능 표를 함께 싣고(레코드 80→88바이트. 이 항목 당시의 값이고, 지금 레코드는 100바이트다(FR-40.10). `font_features`처럼 위치와 길이 한 쌍), 렌더러의 측정은 그 표를 런마다 적용한다. 그래서 `tnum` 런 하나가 있는 Text는 그려지는 폭과 같은 폭으로 측정된다. 검증: Rust와 Kotlin 양쪽 테스트(`fr88_measure_record_carries_span_font_features`, `fr88_measured_span_font_features_match_drawn_text`), 그리고 C 스모크 호스트(`renderer/desktop/c/smoke_host.c`)와 그 레코드 길이 스크립트 테스트가 통과한다.

### FR-85 포커스를 가진 상자가 자기 키를 받는다 (`Done`, [리더, 잠정 2026-11-13], 이슈 #101)

포커스를 받을 수 있는 상자에 키 핸들러(OnKeyDown, OnKeyUp, 있으면 OnKeyPreview)가 있으면, 그 상자 자신이 포커스를 가진 동안에도 키를 받고, 포커스를 가진 자손에서 올라오는 키도 받는다. 자손이 소비한 키는 상자에 가지 않는다.

DOM에서 `tabindex`와 `onkeydown`을 가진 요소는 자기가 포커스를 가진 동안의 키와 자손에서 올라오는 키를 모두 받는다. dioxus-compose의 HTML 경로가 그런 요소를 이 상자로 그리므로, 상자가 둘 중 하나만 받으면 그 요소는 반쯤 죽는다.

수용 기준.
1. 상자 자신이 포커스를 가지면 키 하나에 그 핸들러가 한 번 실행된다. 포커스를 가진 자손 `TextField`가 소비하지 않은 키는 상자에 닿고, 소비한 키는 닿지 않는다(시험 이름 `fr85_a_focused_box_receives_its_own_keys`).

### FR-89 스크롤 컨테이너의 고정 자식 (Sticky) (`Done`, 이슈 #424, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

요청한 쪽: Ember VCS diff 뷰(darkpyonix-ember#249, `TODO(compose-rust#424)`). 가로로 스크롤되는 코드 diff 행 안에서 줄 번호나 체크 열이 화면 밖으로 스크롤되어 사라지지 않고, 시작 가장자리에 고정(pinned)된 채 유지되어야 합니다.

#### 89.1 규칙

1. **`Modifier::sticky()`**: 스크롤 컨테이너(`ScrollRow`, `ScrollColumn`) 안의 자식을, 깊이와 관계없이, 컨테이너의 시작 가장자리에 고정합니다. 컨테이너가 스크롤되어도 고정된 자식은 그 자리에 머무르고, 나머지는 그 아래로 스크롤됩니다.
2. **와이어 인코딩**: `Sticky` 수정자 태그 41, 필드 없음.
3. **렌더러 해석**:
   - `ScrollRow`와 `ScrollColumn`은 내용에 자신의 스크롤 상태를 제공합니다.
   - 렌더러는 `Sticky`를 노드가 그려지는 자리에서 노드의 다른 모든 수정자 바깥에 적용하므로, 배경과 테두리와 잘라내기가 노드와 함께 머뭅니다. 적용하는 것은 배치 시점에 읽은 스크롤 위치만큼의 오프셋(재구성 없음)과, 그 아래로 스크롤되는 것 위에 그려지도록 하는 `zIndex(1)`입니다.
   - 스크롤 컨테이너 밖에서는 아무 일도 하지 않습니다. `LazyRow`와 `LazyColumn`은 이 항목에 들어 있지 않습니다.

#### 89.2 수용 기준

1. `Sticky` 수정자가 와이어 프로토콜에서 인코딩되고 왕복합니다 (`fr89_sticky_modifier_round_trips`).
2. `Modifier::sticky()` 빌더가 올바른 수정자 속성을 생성합니다 (`fr89_modifier_sticky_builder`).
3. Dioxus 작성기(`writer`)가 `"sticky"` 속성을 수신하여 `Modifier::Sticky`로 매핑합니다 (`fr89_writer_maps_sticky_attribute`).
4. `ScrollRow`에서 첫 번째 자식에 `Sticky`를 지정했을 때, 가로로 스크롤되어도 첫 번째 자식의 위치는 뷰포트 시작점에 고정되고 다른 자식만 스크롤됩니다 (`fr89_sticky_child_stays_pinned_during_scroll_row`).
5. `ScrollColumn`에서 첫 번째 자식에 `Sticky`를 지정했을 때, 세로로 스크롤되어도 첫 번째 자식의 위치는 뷰포트 상단에 고정되고 다른 자식만 스크롤됩니다 (`fr89_sticky_child_stays_pinned_during_scroll_column`).
6. `ScrollRow` 안에 중첩된 줄마다 자기 배경을 가진 고정 칸이 있을 때, 스크롤한 뒤에도 각 칸은 뷰포트 시작 가장자리에 머물고 그 자리에 자기 배경을 그립니다 (`fr89_sticky_cell_in_a_nested_line_keeps_its_background`).

### FR-87 비제약 폭 측정 수정자: `unbounded_width` (`Agreed`, 이슈 #634, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md))

요청한 쪽: dioxus-compose의 `Table`(FR-15.5.3, DarkPyonix/dioxus-compose#226). `Content` 열은 `use_node_size`를 통해 지금까지 그려진 가장 넓은 셀 크기로 너비를 맞춥니다. 그러나 Compose 렌더러에서 각 셀은 해당 열 슬롯이 이미 가진 너비(maxWidth) 제약 안에서 측정되므로, 더 넓은 셀이 들어와도 열의 현재 너비로 잘려 측정되며 열 너비가 첫 측정 크기를 넘어 늘어나지 못합니다. 부모의 최대 폭 제약 없이 노드의 본래 크기를 측정하여 `ObserveSize`로 보고하면서도, 현재 프레임의 부모 슬롯 안에는 잘려 배치되도록 하는 수정자가 필요합니다.

#### 87.1 규칙

1. **`Modifier::unbounded_width()` 및 `Modifier::wrap_content_width(unbounded)`**: 노드를 부모의 최대 폭 제약 없이(unbounded width) 측정하도록 지정합니다. `wrap_content_width(true)`는 `unbounded_width()`와 같습니다.
2. **와이어 인코딩**:
   - `UnboundedWidth` 수정자 태그 40. 추가 필드가 없는 0워드(28바이트) 레코드로 전송합니다.
3. **렌더러 해석**:
   - 렌더러의 `ModifierChain`은 `UnboundedWidth`를 부모의 최대 폭 제약 없이(`maxWidth = Constraints.Infinity`) 자식을 측정하고, 부모 레이아웃에는 부모의 제약 폭으로 클램프된 크기를 반환하는 레이아웃 수정자로 변환합니다.
   - `ObserveSize`가 함께 지정된 경우, `UnboundedWidth` 레이아웃 측정을 `onSizeChanged` 직전에 배치하여 `onSizeChanged`가 부모의 최대 폭에 갇히지 않은 내용물의 본래 측정 너비를 수신하도록 합니다.
   - 부모 레이아웃에는 부모의 제약 내로 정렬 및 클램프된 크기를 반환하여 슬롯을 넘치지 않습니다.
   - 그리기는 슬롯에 맞춰 잘립니다. 제약 없이 측정되는 것은 측정뿐이고, 슬롯보다 넓은 내용물은 슬롯 밖에 그려지지 않습니다(레이아웃 수정자 앞의 `clipToBounds()`).

#### 87.2 수용 기준

1. `UnboundedWidth` 수정자가 호스트에서 인코딩되고 렌더러에서 같은 값으로 디코딩됩니다 (`fr87_unbounded_width_round_trips`).
2. `Modifier.unbounded_width()` 및 `Modifier.wrap_content_width(true)` 메서드가 `UnboundedWidth` 수정자를 생성합니다 (`fr87_modifier_unbounded_width_builder`).
3. 폭이 좁게 제약된 부모 안에서 `UnboundedWidth`와 `ObserveSize`를 가진 노드가 부모의 최대 폭보다 넓은 고유 너비를 `ObserveSize`로 보고합니다 (`fr87_unbounded_width_reports_natural_size`).
4. 부모 레이아웃 관점에서는 `UnboundedWidth` 노드의 레이아웃 크기가 부모의 제약 폭으로 유지됩니다 (`fr87_unbounded_width_layout_clamped_to_parent`).
5. 슬롯보다 넓은 내용물은 슬롯에 맞춰 잘려 그려집니다. 슬롯의 오른쪽 가장자리 바로 바깥 픽셀은 내용물의 색이 아니라 뒤의 바탕색입니다 (`fr87_unbounded_width_content_is_clipped_to_the_slot`).

### FR-97 디버거 스택 프레임 줄 색 역할 (`Draft`, 이슈 #1082, [leader, 2026-12-11])

디버거가 멈춘 줄과 사용자가 고른 프레임의 줄을 Code-OSS처럼 글자 밑의 반투명 색으로 칠합니다. 지금은 그 역할이 없어 Ember가 거터 화살표 색(`Tertiary`)을 줄 배경으로 씁니다.

1. `ColorRole`에 `StackFrameHighlight`(47)와 `FocusedStackFrameHighlight`(48)를 덧붙입니다(추가 전용).
2. 모든 디자인 시스템의 밝은 표와 어두운 표에 값이 있습니다. 시작값은 Code-OSS 기본값입니다: `editor.stackFrameHighlightBackground` 밝음 `#FFFF6633`, 어두움 `#FFFF0033`; `editor.focusedStackFrameHighlightBackground` 밝음 `#CEE7CE73`, 어두움 `#7ABD7A4D` (RGBA, ARGB로 옮겨 넣습니다). 앱의 테마 덮어쓰기(FR-13)로 바꿀 수 있습니다.
3. FR-38 기준 22의 `LineBackground`가 이 두 역할을 받습니다. 디자인 시스템이 이미 반투명하게 준 색이므로 그대로 칠합니다.

수용 기준.
1. 두 역할이 와이어에서 왕복하고, Rust 토큰 표와 Kotlin 표가 같은 값을 갖습니다(`fr97_stack_frame_roles_round_trip`, design_system_parity).
2. 밝은 표와 어두운 표에서 각 역할의 `LineBackground`가 편집기 폭 전체를 그 색으로 칠하고, 글자는 그 위에 그대로 보입니다(`fr97_stack_frame_line_background_draws_the_wash`).

비용: `ColorRole`이 46개에서 48개로, 토큰 표가 시스템당 두 행 늘어납니다. 스키마 해시가 바뀌고 프로토콜 벡터를 다시 만듭니다. 경계 진입점, 위젯·속성·이벤트 태그는 늘지 않습니다. 포크의 디자인 시스템 표에도 두 행이 들어가야 design_system_parity가 통과합니다.

### FR-93 앱 생명주기와 저전력 모드를 Host가 압니다 (`Agreed`, `[leader, 2026-12-04, 이슈 #1173]`)

요청한 쪽: darkpyonix-ember의 iOS 클라이언트(darkpyonix-ember#1333). Ember는 플랫폼 접착 코드를 직접 쓸 수 없습니다. 지금 Host는 `LifecycleStop`을 받으면 타이머와 애니메이션을 억제하지만, 앱 코드가 그 상태를 읽을 Rust API가 없습니다. 그래서 Ember Android는 자기 접착 코드를 따로 두고 있습니다. iOS 렌더러는 `LifecycleStart`/`LifecycleStop`을 보내지 않아서, iOS 앱은 백그라운드에서도 Host 타이머가 돕니다. 저전력 모드는 와이어에도 Rust에도 Kotlin에도 없습니다.

#### 93.1 생명주기

- 와이어는 그대로 씁니다. `LifecycleStart`(태그 19)와 `LifecycleStop`(태그 20)의 뜻은 PR-5와 같습니다. 그리는 일이 실제로 멈추는 경계입니다.
- iOS: `UIApplicationDidEnterBackgroundNotification`에서 `LifecycleStop`을, `UIApplicationWillEnterForegroundNotification`에서 `LifecycleStart`를 보냅니다. 장면이 여럿이면 마지막 장면이 백그라운드로 갈 때 한 번, 첫 장면이 돌아올 때 한 번입니다. 앱 단위 알림이 이미 그렇게 오기 때문입니다.
- iOS의 비활성(`willResignActive`/`didBecomeActive`: 제어 센터, 전화, 앱 전환기)은 생명주기가 아닙니다. 그동안에도 화면은 보이고 그리기는 멈추지 않습니다. 지금처럼 `WindowFocusChanged`(FR-53)로 갑니다. 비활성을 `LifecycleStop`으로 치면 전화가 올 때마다 타이머가 멈추고 Android와 뜻이 갈립니다.
- Android: 지금 그대로 `onStop`/`onStart`입니다(PR-5).
- Web: `document`의 `visibilitychange`에서 `document.hidden`이 참이 되면 `LifecycleStop`을, 거짓이 되면 `LifecycleStart`를 보냅니다. 탭이 숨으면 브라우저가 `requestAnimationFrame`을 멈추므로 그리는 일이 실제로 멈추는 경계이고, 뜻이 PR-5와 같습니다. 그래서 모든 대상에서 앱이 같은 훅 하나를 읽습니다.
- 데스크톱(macOS, Windows, Linux): 보내지 않습니다. 창의 최소화와 가려짐은 FR-53의 창 상태입니다.
- 같은 값은 연달아 보내지 않습니다. 시작할 때 앱이 이미 백그라운드이면(iOS의 백그라운드 실행, Web의 숨은 탭에서 연 페이지) 첫 프레임 전에 `LifecycleStop`을 한 번 보냅니다. 앞에서 시작하면 아무것도 보내지 않습니다. Host의 시작값이 실행 중이기 때문입니다.

#### 93.2 저전력 모드

- 새 이벤트 `PowerModeChanged`, 이벤트 태그 85, 이벤트 페이로드 타입 51 `PowerMode`입니다. `ReducedMotionChanged`(FR-41.2), `ColorSchemeChanged`(FR-44)처럼 노드가 아니라 Host에게 오며, `node_id = 0`, `handler_id = 0`입니다.
- 페이로드는 `mode: u32`이고 열거형 `PowerMode`(`Normal = 1`, `Low = 2`, `Unknown = 3`)입니다. 레코드는 20바이트(머리 16, `mode@16`)입니다. 모르는 값은 `ProtocolError`입니다.
- 렌더러가 시작한 뒤 첫 프레임 전에 한 번, 그 뒤 값이 바뀔 때만 보냅니다. 같은 값은 연달아 오지 않습니다.
- 읽는 곳:
  - iOS와 macOS: `NSProcessInfo.processInfo.isLowPowerModeEnabled`, 바뀜은 `NSProcessInfoPowerStateDidChangeNotification`입니다. 이 알림은 아무 스레드에서나 오므로 메인 큐로 옮긴 뒤 보냅니다. 보내기는 PR-1대로 UI 스레드에서만 합니다. macOS 12보다 낮아 값이 없으면 `Unknown`입니다.
  - Android: `PowerManager.isPowerSaveMode`, 바뀜은 `ACTION_POWER_SAVE_MODE_CHANGED` 브로드캐스트입니다.
  - Windows: `GetSystemPowerStatus`의 `SystemStatusFlag`(절전 모드 켜짐)이고, 바뀜은 `GUID_POWER_SAVING_STATUS` 알림 등록으로 압니다.
  - Linux와 Web: 읽을 OS 값이 없으므로 `Unknown`을 한 번 보냅니다.
- 데스크톱의 전원 상태 읽기는 렌더러가 OS에 묻는 것이고 창 코드가 아니므로 포크 규칙(D19)에 걸리지 않습니다.
- **렌더러는 이 값으로 스스로 아무것도 줄이지 않습니다.** 무엇을 늦출지(푸시 주기 등)는 Host의 앱이 정합니다. OS가 이미 하는 일(화면 주사율 제한 등)은 그대로 둡니다.
- 스키마 해시가 바뀌고 `EventPayloadType`이 하나 늘며 프로토콜 벡터에 레코드가 하나 붙습니다. 기존 레코드의 바이트는 그대로입니다.

#### 93.3 Rust API

```rust
pub enum AppLifecycle { Foreground, Background }   // 시작값은 Foreground
pub fn use_app_lifecycle() -> AppLifecycle;        // 구독, 바뀌면 그 컴포넌트를 다시 그립니다
pub fn app_lifecycle() -> AppLifecycle;            // 구독 없는 읽기, 워커 스레드에서도 읽힙니다

pub enum PowerMode { Normal, Low, Unknown }        // 스키마의 와이어 열거형, 시작값은 Unknown
pub fn use_power_mode() -> PowerMode;
pub fn power_mode() -> PowerMode;
```

- `use_reduced_motion`/`reduced_motion`과 같은 짝입니다. 값은 Host의 원자 변수에 두어 PR-3의 워커 스레드(푸시 루프 등)가 UI 스레드를 거치지 않고 읽습니다.
- 워커가 기다릴 수 있도록 바뀔 때 깨우는 구독을 둡니다(`subscribe_app_lifecycle`, `subscribe_power_mode`, 돌려받은 값을 떨어뜨리면 풀립니다). 이 구독이 Ember Android의 접착 코드를 대신합니다.
- `use_app_lifecycle`은 기존 생명주기 억제 상태를 읽는 공개 창입니다. 억제 동작 자체는 바뀌지 않습니다.
- 정상 상태 힙 할당은 0입니다(NFR-9). 이벤트 하나에 원자 쓰기 하나와 구독자 깨우기입니다.

#### 93.4 수용 기준

1. `PowerModeChanged`가 Rust와 Kotlin에서 같은 바이트로 인코딩, 디코딩되고 20바이트입니다. 모르는 `mode`는 `ProtocolError`입니다(`fr93_power_mode_event_round_trips`, `fr93_unknown_power_mode_is_a_protocol_error`).
2. Host: `LifecycleStop`을 받으면 `app_lifecycle()`이 `Background`가 되고 `use_app_lifecycle`을 읽는 컴포넌트만 다시 그려지며, `LifecycleStart`에서 `Foreground`로 돌아옵니다. 기존 타이머 억제는 그대로입니다(`fr93_lifecycle_events_reach_the_app_api`).
3. Host: `PowerModeChanged(Low)`가 `power_mode()`와 구독한 워커 스레드에 닿습니다(`fr93_power_mode_wakes_a_worker_subscription`). 정상 상태 할당은 0입니다(`fr93_power_mode_event_allocates_nothing`).
4. iOS 렌더러(시뮬레이터, `./kotlin test -m ios`): 알림 센터에 백그라운드 진입과 앞 복귀 알림을 직접 게시하면 `FakeHostConnection`이 `LifecycleStop`, `LifecycleStart`를 차례로 한 번씩 받고, 같은 알림을 두 번 게시해도 한 번입니다(`fr93_ios_background_and_foreground_send_lifecycle_once`). `willResignActive`만 게시하면 생명주기 이벤트가 오지 않습니다(`fr93_ios_resign_active_is_not_a_lifecycle_stop`).
5. iOS 렌더러: 시작할 때 `PowerModeChanged`가 첫 프레임 전에 한 번 오고, 전원 상태 알림을 게시하면 값이 바뀐 때만 다시 옵니다(`fr93_ios_power_mode_is_reported_at_start_and_on_change`).
6. Android(에뮬레이터 계측): 같은 시험입니다(`fr93_android_power_mode_is_reported_at_start_and_on_change`). 생명주기는 PR-5의 기존 시험입니다. 에뮬레이터는 `adb shell settings put global low_power 1`로 자동화됩니다.
7. macOS와 Windows 렌더러: 시작할 때 현재 값이 한 번 오고, 전원 상태 알림에서 값이 바뀐 때만 다시 옵니다(`fr93_macos_power_mode_is_reported_at_start_and_on_change`, `fr93_windows_power_mode_is_reported_at_start_and_on_change`). Linux 렌더러는 `Unknown`을 한 번 보냅니다(`fr93_linux_power_mode_is_unknown`).
8. Web 렌더러: `visibilitychange`로 숨으면 `LifecycleStop`, 보이면 `LifecycleStart`가 한 번씩 오고, 같은 상태가 다시 와도 보내지 않습니다. 전원 모드는 `Unknown` 한 번입니다(`fr93_web_visibility_change_sends_lifecycle_once`).
9. 시뮬레이터 실행(#1174): 앱을 띄우고 `xcrun simctl launch`로 다른 앱을 앞에 세웠다가 돌아오면 로그에 `Background` 뒤 `Foreground`가 찍힙니다(`fr93_ios_app_goes_to_background_and_back_on_the_simulator`).

손으로 확인하는 것: 실제 iOS 기기와 macOS, Windows에서 저전력 모드(절전 모드)를 켜고 끄면 재시작 없이 `PowerModeChanged`가 옵니다. 시뮬레이터에는 저전력 모드 스위치가 없어 기준 5는 알림 게시로만 자동화됩니다. 기기 확인은 손으로 하고 이 항목에 날짜와 기기를 적습니다.

### FR-96 `VideoPlayer`와 `AudioPlayer`: 미디어 재생 위젯 (`Agreed`, 이슈 #1168, [leader, 2026-12-04, 이슈 #1168])

플랫폼 재생기가 해독하고, 재생 상태는 Renderer가 갖고, 조작부는 디자인 시스템이 그리는 위젯 두 개다. Compose Multiplatform에는 영상이나 소리를 재생하는 API가 없으므로 Renderer가 대상마다 시스템 재생기를 감싼다.

#### 96.1 결정

1. **영상은 Compose에 그린다.** 플랫폼 재생기가 해독한 프레임을 Renderer가 CPU 메모리로 받아 Compose `ImageBitmap`으로 노드에 그린다. 그래서 영상은 보통 노드이고 자르기, 둥근 모서리, `Alpha`, 변환, 겹침이 다른 노드와 같은 규칙으로 먹으며, 디자인 시스템의 조작부를 영상 위에 겹쳐 그릴 수 있다. 플랫폼 뷰(FR-81)에 영상을 놓는 길은 조작부를 영상 위에 그릴 수 없으므로 쓰지 않는다. Android는 `AndroidView(TextureView)`로 같은 결과를 얻는다. `TextureView`는 Compose의 그리기 순서 안에 있어서 그 위에 조작부를 그릴 수 있고 자르기와 `Alpha`가 먹는다.
2. **GPU 텍스처 가져오기는 지금 하지 않는다.** Compose 공개 API에 외부 GPU 텍스처를 Skia 그림으로 감싸는 길이 없다. CPU 복사 길은 공개 API(`ImageBitmap`, `Canvas`)만으로 된다. 1080p30 영상의 프레임 시간을 측정해 기록하고(기준 13), NFR-9의 10% 예산을 넘는 대상이 있을 때만 그 대상의 GPU 경로를 별도 항목으로 연다.
3. **Renderer와 OS 사이의 cinterop은 허용한다.** "손으로 쓴 JNI, cinterop glue 없음"은 Host와 Renderer 사이 경계 shim에 대한 규칙이다. Windows Media Foundation, Linux GStreamer, Apple AVFoundation을 Renderer가 부르는 것은 OS 라이브러리 바인딩이며 경계(`compose_rust_*`)에 닿지 않는다.
4. **하나의 항목이다.** 재생기, 상태, 이벤트, 명령이 같고 `VideoPlayer`는 그 위에 그릴 면 하나를 더한 것이다. `AudioPlayer`는 영상 없이 증명되는 기준(9)을 따로 갖는다.
5. **재생기 코드는 코어 Renderer에 둔다.** 확장(FR-11)도 같은 Renderer 바이너리에 들어가므로 크기 차이가 없다. 대상마다 Renderer 크기 증가를 재어 이 항목에 적는다.
6. **미디어 키와 Now Playing을 넣는다.** 키보드의 재생 키가 안 먹는 재생기는 데스크톱에서 망가진 것으로 보인다. 백그라운드 재생(앱이 가려져도 계속)은 옵트인 속성이다. iOS의 `UIBackgroundModes audio`와 Android의 포그라운드 서비스는 앱 매니페스트를 바꿔야 하기 때문이다.

#### 96.2 대상별 재생기

| 대상 | 재생기 | 프레임을 Compose로 |
|---|---|---|
| macOS, iOS | AVFoundation `AVPlayer` | `AVPlayerItemVideoOutput`의 `CVPixelBuffer`(BGRA)를 프레임마다 한 번 복사한다 |
| Android | `android.media.MediaPlayer`(의존성 0) | `AndroidView(TextureView)`. ExoPlayer(media3)는 HLS/DASH가 필요해질 때 PR-5의 Maven 좌표로 더하고 그때 크기를 잰다 |
| Windows | Media Foundation `IMFMediaEngine`(Windows 8 이상) | `TransferVideoFrame`으로 BGRA 텍스처에 받고 CPU로 한 번 복사한다 |
| Linux | GStreamer를 실행 중에 연다(`dlopen`), `playbin` + `appsink` | `appsink`의 RGBA 프레임을 복사한다. 열 수 없으면 `MediaError(Unavailable)`이고 대체 내용을 그린다 |
| 웹 | 문서의 숨긴 `<video>`, `<audio>` 요소 | `<video>`의 현재 그림을 `VideoFrame`으로 워커에 넘기고, 워커가 BGRA 픽셀로 바꿔 돌려주면 Skia 메모리로 한 번 복사한다. `VideoFrame`이 없는 브라우저는 `MediaError(Unavailable)`이고 대체 내용을 그린다 |

웹의 영상 경로(`Agreed`, 이슈 #1249, [leader, 2026-12-23]):

- **이유.** 메인 스레드에서 그림을 꺼내면 어느 방법이든 1080p에서 프레임당 8~9.5 ms가 들어 예산(3.33 ms)을 넘는다. 또 Skia는 BGRA로 그리므로 RGBA 그림은 그릴 때마다 형식을 바꾼다. 그래서 꺼내기와 BGRA 변환을 모두 워커에서 한다.
- **지연.** 워커에 있는 그림은 한 번에 하나이고, 그동안 나온 그림은 가장 새 것만 이어서 보낸다. 그림은 약 10 ms 늦게 오므로 한 화면 프레임 늦게 보일 수 있다. 소리는 늦지 않는다.
- **지원하지 않는 브라우저.** `VideoFrame`은 Chrome과 Edge 94, Firefox 130, Safari 16.4부터 있다. 그보다 오래된 브라우저의 `VideoPlayer`는 `MediaError(Unavailable)`이고 대체 내용을 그린다. BGRA로 바로 꺼내지 못하는 브라우저(Safari, Chrome과 Edge 94~126)에서는 워커가 `OffscreenCanvas`로 읽어 빨강과 파랑을 바꾼다.
- **워커를 막는 보안 정책.** 워커는 `blob:` 주소로 만든다. 페이지의 콘텐츠 보안 정책(`worker-src`)이 이를 막으면 역시 `MediaError(Unavailable)`이고 대체 내용을 그린다. 영상을 쓰는 페이지는 `worker-src blob:`을 허용해야 한다.
- `AudioPlayer`는 워커를 쓰지 않으므로 위의 제한을 받지 않는다.

웹뷰는 쓰지 않는다. 웹 대상의 `<video>`와 `<audio>`는 Renderer가 이미 도는 문서의 요소다. 데스크톱이나 모바일에서 웹뷰(FR-92의 `WebView` 포함)로 미디어를 트는 길은 금지다.

#### 96.3 동작

1. **원천.** `url`(문자열: `https:`, `http:`, `file:`) 또는 `asset`(`AssetKind::Bytes`로 등록한 자산 id) 가운데 하나다. 앱 바이트는 짧은 소리와 번들 클립용이고 16MiB를 넘으면 `ProtocolError`이며 그 노드는 원천 없이 그려진다. 긴 미디어는 `file:` URL로 연다. 둘 다 주면 `ProtocolError`이고 둘 다 버린다. SPEC이 약속하는 형식은 MP4(H.264 + AAC)와 MP3뿐이다. 그 밖의 형식(HLS 등)은 플랫폼이 읽으면 읽는다. Linux는 GStreamer의 해당 플러그인이 있을 때 읽는다.
2. **상태는 Renderer가 갖는다(D5).** Host가 말하는 것은 원하는 상태다: `playing`, `muted`, `volume`(0~1, 밖의 값은 끝으로 자른다), `looping`, `rate`(0.5~2.0, 밖의 값은 끝으로 자른다). 재생 위치는 Renderer가 갖는다. 사용자가 조작부나 미디어 키로 멈추면 Renderer는 멈추고 `MediaStateChanged`를 보낸다. Host는 그 값을 자기 상태에 반영한다. `playing`은 TextField의 글처럼 비제어 값이다. 같은 값이 다시 와도 Renderer의 상태를 덮지 않고, 값이 바뀌었을 때만 따른다.
3. **명령.** 재생, 멈춤, 찾기(절대 위치), 상대 찾기는 명령 `MediaAction`이다. 명령은 다음 배치에 실린다(FR-80의 스크롤 명령과 같은 모양). 노드가 아직 화면에 없으면 노드가 생긴 배치에 실린다.
4. **이벤트(Renderer에서 Host로).** `MediaStateChanged`(상태, 길이, 위치)는 상태가 바뀔 때마다 한 번 온다. `MediaPosition`(같은 모양)은 재생 중에 `position_interval_ms`마다 온다. 기본은 1000ms, 0이면 보내지 않고, 100보다 작은 값은 100으로 올린다. 프레임마다 보내지 않는 것은 NFR-9 때문이다. `MediaError`(이유 코드와 문구)는 재생기가 실패할 때 온다. 실패는 이벤트이고 프로세스를 멈추지 않는다(NFR-7).
5. **조작부.** `controls`(기본 true)이면 디자인 시스템이 조작부를 그린다: 재생/멈춤 단추, 끌어서 찾는 진행 막대, 현재 시간과 길이, 음소거 단추. 진행 막대는 그 시스템의 `Slider` 규칙을 따른다. `controls=false`이면 아무것도 그리지 않고 앱이 자기 조작부를 만든다. 전체 화면 단추는 그리지 않는다(7).
6. **접근성.** 각 단추는 이름(재생, 멈춤, 음소거, 음소거 해제)과 단추 역할을 갖고, 진행 막대는 FR-71의 조절 가능 값이다(`setProgress`로 찾는다).
7. **전체 화면.** 이 항목은 전체 화면을 만들지 않는다. 앱이 `VideoPlayer`를 창 전체 크기의 노드로 옮기면 된다. 영상이 보통 노드이므로 노드가 움직여도 재생이 끊기지 않는다(기준 8). 창을 전체 화면으로 만드는 것은 기존 창 API다.
8. **노드의 수명.** 노드를 지우면 재생기를 해제한다. 같은 `key`로 다른 부모에 옮기면(Host가 같은 노드로 옮기면) 재생이 이어진다.
9. **쓸 수 없는 곳.** 재생기를 만들 수 없으면(Linux에서 GStreamer를 열 수 없음 등) `MediaError(Unavailable)`이고 위젯은 자식(대체 내용)을 그린다. 자식이 없으면 빈 면을 그린다. 소리를 낼 장치가 없는 기계에서는 소리 없이 재생한다. 시간은 그대로 흐르고 끝나면 Ended가 온다. 그렇게도 재생할 수 없으면 MediaError(Unavailable)이다. [leader 승인] (darkpyonix leader, 2026-12-27, #1326)
10. **소리 세션.** iOS는 `AVAudioSession` 범주를 `playback`으로 둔다(무음 스위치를 무시하는 것이 미디어 앱의 관례다). 다른 대상은 시스템 기본이다.
11. **미디어 키와 Now Playing.** 재생을 가장 최근에 시작한 미디어 노드가 그 창의 "지금 재생 중"이다. 그 노드가 OS의 재생 키(재생/멈춤, 재생, 멈춤, 다음 찾기, 이전 찾기)를 받고, OS의 지금 재생 중 표시에 제목(`description`, 없으면 URL의 마지막 경로 조각), 길이, 위치, 재생 속도를 알린다. 재생 키로 바뀐 상태는 조작부로 바뀐 상태와 같이 `MediaStateChanged`로 온다. 대상마다: macOS와 iOS는 `MPRemoteCommandCenter`와 `MPNowPlayingInfoCenter`, Android는 `MediaSession`, Windows는 `SystemMediaTransportControls`, Linux는 D-Bus의 MPRIS, 웹은 `navigator.mediaSession`이다. 노드가 지워지거나 끝나면 알림을 거둔다.
12. **백그라운드 재생(옵트인).** `background=true`인 노드는 앱이 가려지거나 백그라운드로 가도 계속 재생한다. 기본(false)은 앱이 백그라운드로 가면 멈추고 `MediaStateChanged(Paused)`를 보낸다. iOS는 앱의 `Info.plist`에 `UIBackgroundModes audio`가 있어야 하고, Android는 Renderer가 내는 포그라운드 서비스(`mediaPlayback` 종류)를 앱 매니페스트에 선언해야 한다. 선언이 없으면 `MediaError(NotAllowed)`이고 기본 동작으로 돌아간다. 데스크톱과 웹은 창이 가려져도 재생이 이어지므로 이 값이 동작을 바꾸지 않는다.
13. **화면 밖.** 스크롤이나 자르기로 노드가 조금도 보이지 않으면 Renderer는 그 재생기의 그림을 받지 않고, 그 재생기 때문에 창을 다시 그리지 않는다. 재생, 소리, `MediaStateChanged`, `MediaPosition`, 끝남은 그대로다. 다시 보이면 가장 새 그림을 그린다. 다른 노드에 가려진 것은 보이는 것으로 친다. [leader 승인] (darkpyonix leader, 2026-12-27, #1360)

`VideoPlayer`만:

- `poster`(래스터 자산 id): 첫 프레임이 준비되기 전과 재생 전에 그린다. 없으면 `ColorRole::SurfaceContainer`(그 시스템의 어두운 면)다.
- `content_scale`: `Image`의 16.3-2 값(`Fit`, `Crop`, `FillBounds`)을 그대로 쓴다. 기본 `Fit`.
- 내재 크기는 영상의 가로세로 비다. 준비되기 전에는 16:9다. 수정자가 크기를 주면 그것을 따른다.
- 조작부는 영상 아래쪽에 겹친다. 재생 중 3초 동안 포인터나 터치가 없으면 사라지고, 멈췄을 때는 남는다.

`AudioPlayer`만:

- `description`(문자열): 조작부 옆에 보이는 글이고(A2UI `AudioPlayer.description`) 접근성 이름이기도 하다.
- 내재 크기는 조작부 한 줄이다(디자인 시스템의 `ListItem` 높이 규칙).

#### 96.4 와이어

경계 진입점은 늘지 않는다. 스키마 해시가 움직인다.

- **위젯**: 50 `VideoPlayer`, 51 `AudioPlayer`. 자식은 대체 내용이다(9).
- **속성**:
  - 258 `MediaUrl`(문자열), 259 `MediaAsset`(`u32` 자산 id), 260 `MediaPlaying`(bool, 없으면 false), 261 `MediaMuted`(bool), 262 `MediaVolume`(f32, 없으면 1), 263 `MediaLooping`(bool), 264 `MediaRate`(f32, 없으면 1), 265 `MediaControls`(bool, 없으면 true), 266 `MediaPositionIntervalMs`(`u32`, 없으면 1000), 267 `VideoPoster`(`u32` 자산 id), 268 `MediaDescription`(문자열), 270 `MediaBackground`(bool, 없으면 false).
  - 핸들러: 269 `OnMediaStateChanged`는 `MediaStateChanged`와 `MediaPosition`을 함께 듣고, 271 `OnMediaError`는 `MediaError`를 듣는다. 위치 보고에 핸들러를 따로 두지 않는 것은 둘이 같은 레코드이고 받는 쪽이 같은 상태를 고치기 때문이다.
  - `content_scale`은 기존 속성 37을 쓴다.
  - 미디어 노드가 아닌 노드에 온 이 속성들은 기존 `TableError.UNSUPPORTED_PROPERTY`다.
- **이벤트**: 86 `MediaStateChanged`와 87 `MediaPosition`은 페이로드 형식 52 `MediaState`다. 40바이트: 머리 16, `state: u32@16`(`MediaState`), 예약 `u32@20`(0), `duration_ms: u64@24`(모르면 `u64::MAX`), `position_ms: u64@32`. 88 `MediaError`는 페이로드 형식 53 `MediaError`다. 28바이트: 머리 16, `code: u32@16`(`MediaErrorCode`), 문구 참조 `(offset: u32@20, len: u32@24)`(`ProtocolError`와 같은 모양). 모르는 상태나 코드는 `ProtocolError`다.
- **명령**: 49 `MediaAction`. 24바이트: 머리 4, `node_id: u32@4`, `op: u16@8`(`MediaOp`), 예약 `u16@10`, 예약 `u32@12`, `position_ms: i64@16`(8바이트 경계). `Play`와 `Pause`에서 `position_ms`는 0이어야 한다. `Seek`은 절대 위치(음수는 0), `SeekBy`는 지금 위치에서 더하는 양이다. 길이 밖은 끝으로 자른다.
- **열거형**: `MediaOp`(`Play=1`, `Pause=2`, `Seek=3`, `SeekBy=4`), `MediaState`(`Loading=1`, `Ready=2`, `Playing=3`, `Paused=4`, `Ended=5`, `Error=6`), `MediaErrorCode`(`Network=1`, `Decode=2`, `Unsupported=3`, `Unavailable=4`, `NotAllowed=5`).
- **자산 종류**: `AssetKind` 7 `Bytes`(FR-92가 예약한 것과 같은 뜻: 형식을 묻지 않는 앱 바이트).
- **오류(NFR-7)**: 모두 `ProtocolError`이고 그 레코드만 버리며 프로세스는 죽지 않는다.
  - 모르는 `MediaOp`, 예약 칸이 0이 아닌 레코드, `Play`/`Pause`의 0이 아닌 위치는 디코딩 오류다.
  - 미디어 노드가 아닌 노드에 온 `MediaAction`, `url`과 `asset`을 함께 준 노드, 16MiB를 넘거나 `Bytes`가 아닌 자산은 새 코드 `TableError.INVALID_MEDIA_COMMAND`(28)다.
  - 없는 `node_id`는 `TableError.UNKNOWN_NODE`다.

#### 96.5 Rust API

```rust
let playing = mutable_state_of(false);
let player = use_media_controller(); // VideoPlayer나 AudioPlayer 하나에 붙는 명령 손잡이

VideoPlayer!(
    MediaSource::url("https://example.com/clip.mp4"),
    poster = POSTER,
    playing = playing.get(),
    controller = &player,
    on_state_changed = move |e: MediaEvent| playing.set(e.state() == MediaState::Playing),
    { Text!("Video is not available here"); } // 대체 내용
);
AudioPlayer!(MediaSource::url("https://example.com/episode.mp3"), description = "Episode 12");
let skip = player.clone();
Button!("Skip 30s", move || skip.seek_by(Duration::from_secs(30)));
```

- `use_media_controller()`는 `play()`, `pause()`, `seek(Duration)`, `seek_by(Duration)`, `seek_back(Duration)`를 갖고, 마지막 보고에서 `state()`, `position()`, `duration()`을 읽는다. 읽는 값은 관찰 상태라서 읽은 composable이 다시 구성된다.
- 매개변수: `muted`, `volume`, `looping`, `rate`, `controls`, `position_interval`, `description`, `background`, `content_scale`(영상만), `poster`(영상만), `on_state_changed`, `on_error`.
- dioxus-compose의 `rsx!` 이름은 그쪽 일이다.

#### 96.6 수용 기준

자동 시험은 데스크톱 macOS Kotlin/Native에서 먼저 돌고, 나머지 대상은 대상마다 같은 이름에 `_<target>` 접미사를 붙인다. 시험 자산은 저장소의 작은 파일이다(2초 MP4 H.264 + AAC, 2초 MP3, 2초 1080p30 MP4).

1. 2초 MP4를 `VideoPlayer`로 열면 `MediaStateChanged`가 `Loading`, `Ready` 순으로 오고 길이가 2000ms ±50이다(`fr96_video_reports_ready_and_duration`).
2. `playing=true`이면 `Playing`이 오고, 1초 뒤 그려진 픽셀이 포스터와 다르며 시험 영상의 1초 프레임 색과 허용 오차 안에서 같다(`fr96_video_draws_decoded_frames`).
3. 끝에 닿으면 `Ended`가 오고, `looping=true`이면 `Ended` 없이 위치가 0으로 돌아간다(`fr96_video_ends_or_loops`).
4. `MediaAction(Seek, 1500)` 뒤 다음 `MediaPosition`이 1500 ±100이다(`fr96_seek_moves_the_position`).
5. 재생 중 정지 프레임에서 Host 할당이 0이고, 경계 호출은 `position_interval_ms`의 주기에만 있다(`fr96_playback_crosses_the_boundary_only_at_the_interval`).
6. `VideoPlayer` 위에 겹친 조작부가 영상 픽셀 위에 그려지고, 둥근 모서리 수정자가 영상 모서리를 자른다(`fr96_controls_and_clip_draw_over_the_video`).
7. 조작부의 재생 단추를 누르면 `Playing`과 `MediaStateChanged`가 오고, 접근성 트리에 이름 있는 재생 단추와 조절 가능한 진행 막대가 있다(`fr96_controls_play_and_are_accessible`).
8. 같은 `key`의 `VideoPlayer`를 다른 부모로 옮겨도 위치가 이어진다(`fr96_moving_the_node_keeps_playback`).
9. `AudioPlayer`로 2초 MP3를 재생하면 1, 3, 4와 같은 결과이고 `description`이 접근성 이름이다(`fr96_audio_player_plays_and_is_named`).
10. 없는 URL은 `MediaError(Network)`, 해독할 수 없는 바이트는 `MediaError(Decode)`이고 프로세스가 멈추지 않는다(`fr96_errors_are_events_not_aborts`).
11. Linux에서 GStreamer를 찾을 수 없게 한 환경은 `MediaError(Unavailable)`와 대체 내용이다(`fr96_linux_without_gstreamer_draws_the_fallback`).
12. `url`과 `asset`을 함께 준 노드, 모르는 `MediaOp`, 미디어 노드가 아닌 노드의 `MediaAction`은 `ProtocolError`다(`fr96_bad_media_records_are_protocol_errors`).
13. 1080p30 영상 재생 중 프레임 시간을 영상 없는 같은 화면과 비교해 기록한다. 예산은 NFR-9의 10% 이내다. 대상마다 숫자를 이 항목에 적는다. 예산을 넘는 대상이 있으면 그 대상의 GPU 텍스처 경로를 별도 항목으로 연다(`fr96_video_frame_cost_is_recorded`).
    - **판정하는 곳을 둘로 나눈다** (`[leader 승인] (darkpyonix leader, 2026-12-27, #1230)`). CI의 기계는 실행마다 속도가 달라서, 제품 코드가 같은데도 웹의 차이가 1.319 ms와 4.351 ms로 나왔다.
      - **실제 기계**: 3.33 ms 예산은 출시마다 대상마다 실제 기계에서 반드시 판정하고, 숫자를 이 항목에 적는다.
      - **CI**: 같은 실행에서 플레이어 없이 그린 1080p 그림을 기준으로 삼아, 거기에 견준 값으로 회귀를 잡는다. 한도는 대상마다 CI에서 10번 이상 잰 값으로 정한다.
      - **바꾸는 조건**: 복사를 되살린 느린 경로가 그 한도에서 실패하는 것을 보인 대상만 CI의 판정을 바꾼다. 그 전까지, 그리고 느린 경로가 갈리지 않는 대상은 계속 CI에서도 3.33 ms로 판정한다.
    - macOS(Apple silicon, 디버그 Kotlin/Native 시험 바이너리, 2026-12-14, 복사 없는 경로): 영상이 있을 때 프레임당 0.811 ms, 없을 때 0.148 ms다. 차이는 0.662 ms로 30 fps 프레임의 1.99%이고, 예산(3.33 ms) 안이다. 그중 플레이어에서 그림을 받는 데 0.11 ms가 든다. 74프레임을 쟀다(`fr96_video_frame_cost_is_recorded_macos`). 복사 경로였던 2026-12-13에는 차이가 9.758 ms(29.3%)였다.
    - iOS(시뮬레이터 iPhone 16, iOS 26.5, Apple silicon Mac, 디버그 시험 바이너리, 2026-12-14, 복사 없는 경로): 영상이 있을 때 프레임당 1.837 ms, 없을 때 0.193 ms다. 차이는 1.644 ms로 4.94%이고, 예산 안이다. 그중 그림을 받는 데 0.632 ms가 든다. 74프레임을 쟀다(`fr96_video_frame_cost_is_recorded_ios`). 시뮬레이터는 영상을 CPU로 디코딩하므로 기계가 바쁘면 숫자가 크게 오른다. 시뮬레이터가 부팅 중이던 같은 날의 다른 실행에서는 차이가 9.175 ms였고 그중 4.151 ms가 그림을 받는 시간이었다.
    - Linux(CI x64 가상 기계, 디버그 Kotlin/Native 시험 바이너리, 2026-12-28, 복사 없는 경로): 영상이 있을 때 프레임당 0.779 ms, 없을 때 0.199 ms다. 차이는 0.579 ms로 30 fps 프레임의 1.74%이고, 예산(3.33 ms) 안이다. 그중 플레이어에서 그림을 받는 데 0.077 ms가 든다. 75프레임을 쟀다(`fr96_video_frame_cost_is_recorded_linux`). 앞선 실행에서는 0.494 ms였고, 복사 경로였던 2026-12-27에는 7.944 ms였다.
    - Windows(CI x64 가상 기계, 디버그 Kotlin/Native 시험 바이너리, 2026-12-28, 복사 없는 경로): 영상이 있을 때 프레임당 2.788 ms, 없을 때 0.143 ms다. 차이는 2.645 ms로 30 fps 프레임의 7.94%이고, 예산(3.33 ms) 안이다. 그중 플레이어에서 그림을 받는 데 0.041 ms가 든다. 74프레임을 쟀다(`fr96_video_frame_cost_is_recorded_windows`). 색 변환은 미디어 스레드가 하고 한 장에 평균 1.702 ms가 들며, 이 차이에 들지 않는다. 고치기 전의 CI 실행에서는 3.9~4.9 ms였다.
    - Apple 대상(macOS, iOS)의 복사 없는 경로(`Agreed`, 이슈 #1230, 구현됨, 실제 화면 확인 전, [leader, 2026-12-14]): 영상 출력에서 IOSurface 기반 BGRA 버퍼를 받아, 그 메모리를 복사하지 않고 Skia 그림으로 넘기고, `ImageBitmap`을 거치지 않고 Skia 캔버스에 바로 그린다. Renderer는 픽셀을 CPU로 복사하지 않는다. GPU로 올리는 일은 Skia가 한다. 2026-12-13에 정했던 Metal 텍스처로 감싸는 경로를 이 경로가 대신한다. 이유는 측정이다(macOS, Apple silicon, 디버그 Kotlin/Native 시험 바이너리, 1080p30, 2026-12-14). 영상 없는 같은 화면보다 프레임당 더 드는 시간이, Metal 표면에 그릴 때 지금 경로는 2.74 ms이고 이 경로는 1.51 ms다(GPU를 기다리는 flush로는 3.78 ms와 1.65 ms). 지금 경로에는 복사가 셋 있었다: `memcpy` 0.90 ms, `Image.makeRaster` 0.74 ms, `toComposeImageBitmap()` 안의 비트맵 복사 약 0.9 ms. `ImageBitmap`은 그림을 비트맵으로 다시 복사하므로 GPU 그림을 `ImageBitmap`으로 넘기면 CPU로 되읽힌다. 감싼 텍스처는 Skia의 올리기(많아야 약 1.4 ms)만 더 줄이는데, skiko가 드러내지 않는 promise image가 있어야 한다. GPU 그림은 자기 컨텍스트의 스레드에서 만들고 해제해야 하는데, iOS의 그리기는 별도 큐에서 돌고 Kotlin/Native는 Skia 객체를 정리 스레드에서 해제하기 때문이다. 그러려면 포크에서 skiko의 C++ 절반을 Apple 대상 셋에 대해 빌드해야 한다. 감싼 Metal 텍스처 경로는 이 경로로도 예산을 넘는 대상이 있을 때만 별도 항목으로 연다. 수용 기준은 단언을 바꾸지 않은 `fr96_video_frame_cost_is_recorded_macos`와 `fr96_video_frame_cost_is_recorded_ios`가 통과하고 그 숫자가 이 항목에 적히는 것, `fr96_video_draws_decoded_frames`가 두 대상에서 그대로 통과하는 것이다. 1080p 영상은 macOS와 iOS의 실제 화면에서 손으로도 확인한다.
14. 와이어의 위젯, 속성, 이벤트, 명령이 Rust와 Kotlin에서 같은 바이트로 인코딩되고 디코딩된다. 체크인된 프로토콜 벡터에 덧붙고 기존 레코드는 그대로다(`fr96_media_records_round_trip`).
15. 재생 중인 노드가 미디어 키의 재생/멈춤으로 멈추고 `MediaStateChanged(Paused)`가 오며, OS의 지금 재생 중 정보에 제목과 길이가 있다(`fr96_media_keys_and_now_playing`). OS 쪽 표시는 대상마다 손으로도 확인한다.
16. `background=false`인 노드는 앱이 백그라운드로 가면 `Paused`가 오고, `background=true`인 노드는 계속 `Playing`이다(`fr96_background_playback_is_opt_in`, iOS와 Android).
17. 화면 밖(96.3의 13)의 `VideoPlayer`는 그림을 받지 않고 위치와 끝남을 그대로 보내며, 다시 보이면 그림을 받는다(`fr96_a_video_out_of_view_plays_on_without_its_pictures`). 안 보이는 동안 멈춘 영상은 멈춘 자리의 그림을 그린다(`fr96_a_video_paused_out_of_view_shows_its_last_picture`). 그동안 창은 쉰다(`fr96_a_video_out_of_view_lets_the_window_rest`). 진짜 재생기로도 제때 끝난다(`fr96_a_video_out_of_view_ends_on_time_windows`, `fr96_a_video_out_of_view_ends_on_time_linux`).

손으로 확인하는 것:

- 소리가 실제로 들리는지, 영상과 소리가 맞는지(립싱크). 자동 시험은 상태와 픽셀까지다.
- iOS 무음 스위치, Android 오디오 포커스(전화가 오면 멈추는지).
- 웹의 자동 재생 정책이 브라우저마다(Safari, Chrome, Firefox) 같은 결과인지. 소리 있는 재생이 사용자 동작 밖에서 막히면 `MediaError(NotAllowed)`다.
- 화면 낭독기로 조작부를 쓰는 것(§7 체크리스트에 항목을 더한다).
- Windows의 HDR과 색 공간, 높은 배율 화면에서 영상이 흐리지 않은지(FR-82).
- 대상마다 OS의 지금 재생 중 표시와 재생 키.

## 4. 경계 프로토콜

### FR-86 오늘 날짜와 지역 시각 (`Agreed`, 이슈 #630)

요청한 쪽: darkpyonix-ember와 샘플(todo의 오늘 날짜 머리, 지난 일과 오늘과 다가올 일 묶음, 오늘과 내일과 다음 주 일정). 화면이 사용자의 시간대로 오늘 날짜를 읽을 방법이 어느 플랫폼에서도 없습니다.

- `compose_rust::time::today() -> LocalDate { year, month, day, weekday }`와 `now_local() -> LocalDateTime`(사용자의 시간대). 데스크톱, iOS, Android는 OS의 시간대를, 웹은 브라우저의 시간대를 씁니다. Host가 직접 읽으므로 경계 함수와 와이어는 늘지 않습니다(웹은 JS `Date`).
- 날짜가 바뀌면(자정, 또는 사용자가 시간대를 바꾸면) `subscribe_date_change(notify)`가 한 번 깨웁니다.

수용 기준:
1. 시간대를 고정한 시험 환경에서 `today()`가 그 시간대의 날짜와 요일이고, UTC와 날짜가 다른 시각에도 그 시간대의 날짜입니다(fr86_today_in_the_user_time_zone).
2. 자정을 넘기면 날짜 변경 알림이 한 번 옵니다(fr86_date_change_wakes_once).

### PR-1 호출 모델: 동기·동일 스레드 직접 호출 (`Done`)

**검증 방식에 관하여(2026-09-22):** 이 항목에는 `pr1_`로 시작하는 테스트가 없습니다. 없어도 되는 종류입니다. 여기 적힌 것은 기능이 아니라 구조에 관한 금지이고("큐를 두지 않는다"), 구조는 그것을 어겼을 때 다른 데서 깨지는 방식으로 지켜집니다. 동기 반환값은 `dispatch_event`의 반환을 확인하는 테스트들이, 호출 비용은 `boundary_call_cost.rs`가 지키고 있습니다.
옛 React Native 브리지처럼 비동기 큐를 두면 병목이 생깁니다. 비동기 큐는 동기 반환값을 받을 수 없고, 스레드 홉 때문에 최대 1프레임 지연이 생깁니다. 그래서 JSI처럼 **같은 스레드에서 서로를 직접 호출**합니다.

- VirtualDom은 **Renderer의 UI 스레드에서** 돕니다. 이 스레드는 Host의 전용 스레드가 아닙니다.
- 사용자 입력이 들어오면 Renderer가 Host 핸들러를 직접 호출합니다. Host는 그 자리에서 핸들러를 실행하고 diff를 계산한 뒤, 결과 Mutation 배치와 반환값을 돌려줍니다.
- 동기 반환값을 지원합니다. 예: `onKeyEvent`의 "처리됨" 여부. Enter는 제출, Shift+Enter는 줄바꿈으로 나누는 처리가 여기에 해당합니다. 표현 방식은 FR-12를 따릅니다.
- 경계에 비동기 큐를 두지 않습니다. 스레드 간 통신은 PR-3의 wake 신호 하나뿐입니다.
- 측정 호출(PR-2.1)은 Renderer가 Host를 부른 호출 안에서 Host가 Renderer를 다시 부르는 **같은 스레드의 재진입**입니다(2026-10-03 소유자 승인). 이 호출 때문에 큐나 스레드가 생기지 않습니다.
- 수용 기준: 배치 버퍼가 큐가 아니라 한 호출의 인자입니다. 호출이 돌려준 배치는 그 호출 스택 안에서 소비되고, 다음 호출에는 남아 있지 않습니다(`pr4_the_batch_buffer_is_an_argument_and_not_a_queue`, `pr4_nothing_is_left_for_a_third_call`). **(통과)**
- 수용 기준: 핸들러의 동기 반환값이 그 호출의 반환으로 돌아옵니다(`fr12_key_consumption_is_returned_and_does_not_leak`). **(통과)**
- 수용 기준: Host의 초기화가 Renderer의 UI 스레드에서 돕니다(`pr3_init_runs_on_a_different_thread_than_launch`). **(통과)**

기준을 2026-09-22에 적었습니다. 이 항목은 기능이 아니라 구조에 관한 금지("큐를 두지 않는다")여서, 그것을 지키는 테스트들은 다른 요구사항의 이름을 달고 있습니다. 여기에 인용해 두는 편이, 테스트 수를 세다가 0을 보고 미구현으로 읽는 것보다 낫습니다.

### PR-2 경계 표면 (`Done`)
경계는 primitive, 포인터, 길이만 씁니다(GraalVM `@CEntryPoint` 제약). 함수는 호출 방향에 중립적인 **논리 연산**으로 정의하고, 플랫폼별 심은 코드젠(FR-7)이 생성합니다. 사람이 JNI나 cinterop 코드를 직접 쓰지 않습니다.

C 심볼은 Rust 쪽 관례(snake_case, 크레이트 이름 접두사)를 따릅니다. Kotlin 쪽 선언은 코드젠이 Compose 관례에 맞춰 생성합니다. 명명 규칙 전체는 PR-7에 있습니다.

Renderer → Host (Rust가 export):
```c
// 핸드셰이크: 스키마 해시, 버전, LoopMode를 교환하고 초기 트리 배치를 받습니다
int32_t compose_rust_host_init(const uint8_t* handshake, uint32_t len, MutationBatch* out);
// 이벤트 1건 처리: 핸들러를 실행한 뒤 diff를 계산하고, 결과 배치와 반환값을 돌려줍니다
int32_t compose_rust_host_dispatch_event(const uint8_t* event, uint32_t len, MutationBatch* out);
// 프레임 요청 이후 호출: 워커에서 온 상태 변경을 반영해 diff를 계산합니다
int32_t compose_rust_host_render_frame(uint64_t frame_time_nanos, MutationBatch* out);
void    compose_rust_host_release_batch(MutationBatch* batch);
void    compose_rust_host_shutdown(void);
```

Host → Renderer (Kotlin이 export):
```c
int32_t compose_rust_renderer_run(void);            // LoopMode::Renderer일 때만. 블로킹
void    compose_rust_renderer_request_frame(void);  // 스레드 안전. 다음 프레임에 render_frame 예약
// 측정: 요청 레코드 count개를 읽고 결과 레코드 count개를 채웁니다. UI 스레드에서만, 동기(PR-2.1)
int32_t compose_rust_renderer_measure(const uint8_t* requests, uint32_t len,
                                      uint32_t count, MeasureResult* results);
// 화면 밖 그리기(FR-54.4): 초기 트리 배치 하나를 창 없이 그려 rgba에 width_px * height_px * 4바이트를 채웁니다.
// at_ms가 -1이면 애니메이션이 끝날 때까지(최대 10초) 갑니다. 그린 가상 시각(ms, 0 이상)이나 음수 오류를 돌려줍니다
int32_t compose_rust_renderer_draw_offscreen(const uint8_t* batch, uint32_t batch_len,
                                             int32_t width_px, int32_t height_px, float scale,
                                             int64_t at_ms, uint8_t* rgba, uint32_t rgba_len);
```

- `LoopMode`
  - `LoopMode::Renderer`: Desktop, iOS. Rust `main`에서 `dioxus_compose::launch(app)`가 `compose_rust_renderer_run`을 호출합니다.
  - `LoopMode::Platform`: Android, Web. 플랫폼이 루프를 소유하고, Renderer가 먼저 `compose_rust_host_init`을 호출합니다.
  - 사용자 코드는 `fn app() -> Element`뿐이라 두 모드에서 동일합니다.
- GraalVM에서는 진입점마다 `IsolateThread*`가 붙습니다. 코드젠이 이를 숨깁니다. isolate는 프로세스당 1개입니다.
- `dispatch_event`와 `render_frame`이 반환한 배치는 Renderer가 **같은 호출 스택 안에서** 적용하고 즉시 `release_batch`합니다. 배치를 쌓아 두는 큐는 없습니다.
- 배치 하나는 단일 스냅샷 트랜잭션(`Snapshot.withMutableSnapshot`)으로 적용합니다. 중간 상태가 화면에 그려져서는 안 됩니다.

**검증 (2026-09-21, macOS arm64 + iOS 시뮬레이터)**

데스크톱용 C 스모크 호스트(`desktop/c/smoke_host.c`)를 **한 글자도 고치지 않고** iOS 정적 아카이브에 링크해 실행했습니다. 같은 `main`, 같은 다섯 개 `compose_rust_host_*` 함수가 GraalVM native-image 공유 라이브러리와 Kotlin/Native 아카이브 양쪽에 그대로 붙습니다. 경계 표면이 두 런타임에서 하나라는 근거입니다.

```
compose_rust_host_init: 180 bytes, 8 records
compose_rust_host_dispatch_event: click 1
```

- 핸드셰이크와 초기 배치(180바이트, 8레코드)가 양쪽에서 바이트 단위로 동일합니다.
- 시뮬레이터에서 버튼을 탭하면 `dispatch_event`가 Rust 핸들러까지 도달합니다. `simctl`에 탭 명령이 없어 이 확인은 자동화되지 않습니다. `ios-smoke-test.sh --await-click`으로 사람이 실행합니다. CI는 이 플래그 없이 기동과 렌더링까지만 증명합니다.
- iOS에는 isolate가 없어 `@CName`이 공개 심볼을 Kotlin 함수에 직접 붙입니다. isolate 심이 하던 나머지 역할은 Kotlin/Native 런타임과 `NSThread.isMainThread` 검사가 대신합니다.
- Web은 검증되었습니다(PR-6의 검증 절). 같은 다섯 개 논리 연산이 브라우저에서도 그대로 서고, 초기 배치와 클릭 왕복이 공유 메모리 위에서 돕니다. **Android는 2026-09-22 API 36 에뮬레이터에서 확인했습니다.** 같은 다섯 연산이 생성된 JNI 심을 통해 서고, 화면이 그려지며, 워커의 프레임 요청이 경계를 넘어옵니다. 호출당 비용도 그 자리에서 쟀습니다(PR-5의 수용 기준 1).

### PR-2.1 측정 호출 (`Agreed`, 진행 중, 이슈 #106)

> **현황(2026-10-25).** 측정 진입점은 develop에 있습니다. FR-40과 함께 PR #110(`feat/measure-call`)으로 병합되었습니다.

**무엇을 하나.** Host가 자기 레이아웃을 계산하는 도중에, 텍스트 한 덩이나 이미 보낸 위젯 하나가 주어진 제약 안에서 차지할 크기를 Renderer에게 묻습니다. Renderer는 **그릴 때와 같은 글꼴 해석, 같은 Density와 글꼴 배율, 같은 디자인 시스템 타입 스케일**로 재서 그 자리에서 돌려줍니다. 측정값과 그려진 크기가 같다는 것이 이 호출의 존재 이유입니다.

**한 번에 여러 개.** 호출 하나가 요청 N개를 싣습니다. 레이아웃 한 번에 텍스트 잎이 수백 개 나오고(사이드바 하나에 약 200개), Taffy는 같은 잎에 min-content, max-content, 정해진 폭을 차례로 묻습니다. 잎마다 경계를 건너면 그 비용이 쌓입니다. Host는 레이아웃 한 번에 이 호출을 여러 번 불러도 됩니다.

**요청 버퍼.** 배치 버퍼(PR-4)와 같은 형식입니다. 앞에 고정 길이 요청 레코드 `count`개가 있고, 그 뒤 페이로드 영역에 UTF-8 텍스트와 스팬 레코드가 놓입니다. 레코드는 페이로드를 `(offset, len)`으로 가리킵니다. serde 형식은 쓰지 않고, 레코드 레이아웃은 Rust 스키마에서 codegen이 만듭니다(FR-7).

요청 레코드는 종류 태그로 시작합니다:

- `MeasureText = 1`
  - `text: (offset, len)`. UTF-8이고, 공백 접기와 `text-transform`은 Host가 이미 적용한 최종 문자열입니다.
  - `spans: (offset, count)`. FR-26의 스팬 레코드를 그대로 씁니다. 크기에 영향을 주지 않는 칸(색, 링크 핸들러)은 무시합니다.
  - 기본 글자 모양:
    - `font: FontRef` (FR-40, `TypeRole::None`일 때만)
    - `type_role: TypeRole`. 노드 단위 글꼴, `TypeRole::None`, 그리고 아래 HTML 텍스트 칸(`tab_size`, `word_break`, `overflow_wrap`, `absolute_size`)이 그리기에도 같은 뜻으로 서는 것은 FR-40의 요구사항입니다. 측정과 그리기는 그 칸들을 같은 해석 함수로 풉니다.
    - `font_size: f32` (0이면 역할의 값)
    - `font_weight: u16` (0이면 역할의 값)
    - `italic: u8`
    - `letter_spacing: f32` (NaN이면 역할의 값)
    - `line_height: f32` (NaN이면 normal)
    - `line_height_em: f32` (NaN 또는 0 이하이면 지정 없음). 글자 크기의 배수인 행간이고, 있으면 `line_height`보다 이깁니다(FR-40 10번, 이슈 #1139). 레코드 끝 96에 놓여 레코드가 **100바이트**가 됩니다.
    - `max_lines: u32` (0이면 제한 없음)
    - `wrap: u8` (0은 줄을 바꾸지 않음. CSS `nowrap`, `pre`)
    - `tab_size: u8` (CSS `tab-size`, 기본 8). 탭은 다음 탭 위치까지 차지합니다.
    - `word_break: Normal | KeepAll | BreakAll`, `overflow_wrap: Normal | Anywhere | BreakWord`
    - `absolute_size: u8`. 1이면 시스템 글꼴 배율을 적용하지 않습니다(CSS px). 측정과 그리기에 똑같이 적용됩니다.
    - `zoom: f32`. 이 요청이 속한 HTML 영역의 확대 배율 `k`(FR-43). 0이면 1입니다. Renderer는 `Density(density × k, fontScale = 1)`로 잽니다. 배율을 Renderer의 상태로 두지 않고 요청마다 싣는 것은, Host 하나가 서로 다른 배율의 HTML 영역을 여럿 가질 수 있기 때문입니다.
  - `span_metrics: (offset, count)`(소유자 승인 2026-10-25, 이슈 #930). FR-40 기준 8의 `SpanMetrics` 곁 표(16바이트 항목)를 가리킵니다. `spans`와 `span_fonts`처럼 요청 버퍼의 페이로드 영역에 놓이고, 복사할 때 offset을 옮기는 함수는 `SpanFonts`와 같은 것을 씁니다. `font_features`가 72/76, `span_features`가 80/84를 쓰므로 `MeasureText` 요청 레코드는 88바이트에서 **96바이트**가 됩니다: `span_metrics_offset@88 u32`, `span_metrics_count@92 u32`. `MeasureNode`는 그대로입니다. 스키마 해시가 다른 렌더러는 핸드셰이크에서 거절됩니다.
  - **Renderer는 받은 문자열의 공백을 자르거나 접지 않습니다.** 공백 접기(`normal`, `pre-line`)는 Host의 일입니다. `pre`는 그대로 보낸 문자열과 `wrap = 0`, `pre-wrap`은 그대로 보낸 문자열과 `wrap = 1`입니다.
  - 제약 `constraint: MinContent = 1 | MaxContent = 2 | AtMost = 3`과 `width: f32`(`AtMost`일 때만 씀). 결과는 다음과 같습니다.
    - `MinContent`: 가장 긴 끊을 수 없는 조각의 폭. Compose `ParagraphIntrinsics.minIntrinsicWidth`.
    - `MaxContent`: 줄을 바꾸지 않은 폭. `maxIntrinsicWidth`.
    - `AtMost(w)`: 폭 `w` 안에서 줄을 바꿨을 때의 크기.
- `MeasureNode = 2`
  - `node: NodeId`. Host가 이미 보냈고 Renderer가 이미 적용한 노드입니다.
  - 제약 `min_width, max_width, min_height, max_height: f32`. 제한 없음은 `+inf`입니다.
  - `zoom: f32`. `MeasureText`와 같은 뜻입니다.
  - 그 노드의 하위 트리를 Compose 레이아웃이 주어진 제약에서 잴 때의 크기를 돌려줍니다.

**결과 레코드** (`MeasureResult`, 32바이트):
- `width, height: f32`
- `first_baseline, last_baseline: f32`. 기준선이 없으면 NaN입니다.
- `last_line_width: f32`. 마지막 줄의 폭으로, 그 뒤에 이어지는 인라인 내용을 놓는 데 씁니다. 노드면 NaN입니다.
- `line_count: u32`. 노드면 0입니다.
- `flags: u32`. 비트 0 `truncated`는 `max_lines` 때문에 글자가 잘렸다는 뜻입니다.
- `status: u32`

`status` 값:
- `Ok = 0`
- `UnknownNode = 1`: 아직 적용되지 않았거나 없는 노드
- `Malformed = 2`: 레코드가 버퍼 밖을 가리킴

단위는 레이아웃 속성과 같은 dp입니다.

**반환값.** 0이면 성공입니다. 레코드 하나가 잘못된 것은 그 레코드의 `status`로 알리고 나머지는 잽니다. 버퍼 전체를 읽을 수 없으면 음수를 돌려줍니다. 이때 Host는 `ProtocolError`를 내고(NFR-7) 그 레이아웃을 크기 0으로 계속합니다. 프로세스는 멈추지 않습니다.

**스레드와 재진입(PR-1, PR-3).**
- UI 스레드에서만 부릅니다. 보통은 Renderer가 Host를 부른 호출(`render_frame`, `dispatch_event`, `init`) 안에서 Host가 다시 Renderer를 부르는 재진입이고, 같은 스레드, 같은 호출 스택입니다. 큐도 스레드 홉도 없습니다.
- 다른 스레드에서 부르면 아무것도 재지 않고 음수를 돌려줍니다.
- 텍스트 측정은 composition 밖에서 돕니다. 현재 `Density`, `FontFamily.Resolver`, 디자인 시스템 타입 스케일로 만든 `TextMeasurer`를 씁니다.
- **같은 호출에서 아직 적용되지 않은 노드는 잴 수 없습니다.** 지금 계산 중인 배치는 Host가 돌려준 뒤에야 적용되기 때문입니다. 그런 노드는 `UnknownNode`가 됩니다. Host는 새로 만든 위젯을 한 프레임 동안 CSS 크기로 놓고 다음 프레임에 잴 수 있습니다.

**캐시.** Host는 `(텍스트, 모양, 제약)`마다 한 프레임 동안 결과를 캐시합니다. Renderer도 캐시할 수 있지만, 결과가 캐시에 의존해서는 안 됩니다.

**Rust 쪽 API.** 사용자 코드는 경계 함수를 직접 부르지 않습니다(PR-3). 어댑터와 compose-rust 런타임은 `compose_rust::measure`의 안전한 API로 부릅니다. 이 API는 Host의 프레임 작업 안에서만 측정기를 내주고, 그 밖에서는 `Err`를 돌려줍니다.

**플랫폼.** desktop(K/N과 native-image), iOS, Android, Web 모두 같은 논리 연산입니다. 심은 codegen이 만듭니다.
- Web(PR-6): 요청과 결과 버퍼가 공유 `WebAssembly.Memory` 안에 있고, Kotlin이 그 자리에서 읽고 씁니다.
- Android: 생성된 JNI 심이 UI 스레드에 이미 붙어 있는 `JNIEnv`로 부르고, 버퍼는 direct `ByteBuffer`로 감쌉니다. 복사하지 않습니다.
- 스키마 해시가 바뀝니다.

**테스트용 Renderer.** stand-in renderer와 mock renderer도 이 함수를 갖습니다. 결정적인 가짜 메트릭(글자당 고정 폭)을 돌려주므로, Rust 테스트가 실제 렌더러 없이 돌 수 있습니다.

### 수용 기준

1. **측정값과 그려진 크기가 같습니다.** 같은 텍스트와 모양을 `AtMost(w)`로 잰 결과와, Renderer가 폭 `w`의 `Text` 노드로 그린 결과의 높이, 첫 기준선, 줄 수가 비트 단위로 같습니다. **너비는 반올림하지 않은 값입니다**(#1107, 리더 승인 2026-11-27): 줄을 바꾼 글의 가장 넓은 폭(`min(maxIntrinsicWidth, w)`)을 소수로 돌려주고, 그려진 상자는 그 값을 장치 픽셀 단위로 올린 크기입니다. HTML 레이아웃은 글자 폭을 소수로 더해 나가므로, 정수로 올린 값을 돌려주면 한 덩이마다 1~2 px씩 넓어지고 한 줄에 놓인 덩이들의 오차가 쌓입니다(탭 줄 하나에서 4.97 px). 그 대신 **텍스트 노드에 준 폭 제약은 장치 픽셀로 바꿀 때 올리고 내리지 않습니다.** Host가 잰 소수 폭(예: 88.44 dp)을 그대로 노드 폭으로 주면 반올림한 88 px 제약에서 마지막 낱말이 다음 줄로 넘어가기 때문입니다. 대상은 다음 네 가지입니다.
   - 라틴
   - 한국어(단어 경계 줄바꿈)
   - 이모지
   - 스팬이 섞인 문단

   마지막 줄 폭과 `truncated`도 같아야 합니다. 같은 기준을 FR-40의 칸에도 적용합니다. 한국어 `word_break`의 `Normal`과 `KeepAll`, 탭이 든 `pre` 문자열, `absolute_size` 문자열입니다.

   (pr2_measured_text_matches_the_drawn_text, Kotlin 측 테스트. 소수 너비는 pr2_measured_width_is_not_rounded_to_whole_pixels, 그 폭을 받은 노드가 줄을 더 바꾸지 않는 것은 pr2_a_text_given_its_measured_width_keeps_its_lines)
2. `MinContent`와 `MaxContent`가 Compose `ParagraphIntrinsics`의 `minIntrinsicWidth`, `maxIntrinsicWidth`와 같습니다(pr2_intrinsic_widths_match_compose).
3. 이미 적용된 노드를 잰 크기가, 같은 제약에서 Compose 레이아웃이 그 노드에 준 크기와 같습니다. 대상은 `Button`, `TextField`, `Column` 안의 `Text` 둘입니다(pr2_measured_node_matches_its_layout).
4. 아직 적용되지 않은 노드는 `UnknownNode`를 받고, 같은 호출의 나머지 요청은 정상으로 잽니다(pr2_unknown_node_is_reported_per_record).
5. 재진입:
   - `render_frame` 안에서 Host가 측정을 부르면 같은 스레드, 같은 호출 스택에서 답을 받습니다(pr1_measure_is_answered_inside_the_host_call).
   - 다른 스레드에서 부르면 음수를 받고, 프로세스는 계속 돕니다(pr3_measure_off_the_ui_thread_is_refused).
6. 잘못된 버퍼는 `ProtocolError`가 되고 프로세스를 멈추지 않습니다(nfr7_malformed_measure_buffer_is_a_protocol_error).
7. 비용(NFR-9):
   - 사이드바 하나 분량(텍스트 잎 200개, 잎마다 min, max, 정해진 폭 세 번, 캐시가 빈 상태)을 재는 벤치마크를 둡니다.
   - 같은 600건을 Kotlin에서 `TextMeasurer`로 직접 잰 시간 대비, 경계를 건넌 측정의 추가 비용이 10% 이하입니다.
   - 그 절대 시간을 플랫폼별로 기록합니다.
   - (`benches/measure_sidebar`, 수치는 이 항목 아래에 기록)
8. 다섯 플랫폼(macOS, Linux, Windows, iOS, Android)과 Web에서 기준 1의 라틴 경우가 통과합니다. CI 스모크로 확인합니다.
9. `MeasureText` 요청 레코드에서 `span_metrics`의 offset과 길이가 88과 92에 고정됩니다(pr2_measure_record_carries_span_metrics). 레코드가 96바이트였던 것은 이슈 #1139 전까지입니다.
10. `MeasureText` 요청 레코드가 100바이트이고 `line_height_em`이 96에 고정됩니다(pr2_measure_record_carries_line_height_em).

### PR-3 스레드 규칙 (`Done`)
- VirtualDom, 사용자 컴포넌트, 모든 `compose_rust_host_*` 호출은 Renderer UI 스레드에서만 실행합니다. 그래서 락이 필요 없습니다.
- **UI 스레드에서 도메인 작업을 금지합니다.** 네트워크, 파일 I/O, 프로세스 관리 같은 작업은 Host 워커 스레드(tokio 등)에서 돌립니다. 워커는 Dioxus signal로 상태를 갱신하고, Host가 내부에서 `request_frame`을 호출합니다. 사용자 코드는 경계 함수를 직접 부르지 않습니다.
  - **웹에서는 `with_worker`가 일을 UI 스레드에서 그 자리에서 돌립니다**. 바로 위의 금지에 대한 명시적인 예외입니다. PR-6의 메모리 모델에서 공유되지 않는 `WebAssembly.Memory` 하나를 Kotlin/Wasm이 소유하므로, Rust가 그 메모리 위에서 일을 맡길 다른 스레드가 없습니다. `with_worker`가 돌려준 future는 처음 poll될 때 일을 실행하고 그 결과로 끝납니다. 그동안 페이지는 멈추므로, 웹에서 이 예외가 감당할 수 있는 것은 짧은 일뿐입니다.
  - **애플리케이션과 샘플은 스레드를 직접 시작하지 않습니다.** 워커의 일은 언제나 `with_worker`를 거칩니다. 그래야 같은 코드가 데스크톱과 모바일에서는 워커 스레드에서, 웹에서는 UI 스레드에서 돌고, 스레드를 만들 수 없는 웹에서 스레드 생성이 실패해 패닉하는 경로가 없습니다.
  - 수용 기준: 웹 빌드의 모든 샘플 페이지가 페이지 오류 없이 첫 화면을 그립니다. CI가 `samples-web` 페이지를 Chromium으로 열어 확인합니다(`fr22_web_every_sample_draws_without_a_page_error`). **(구현됨: `.github/scripts/check-sample-pages.mjs`, [leader, 2026-11-21])**
- `request_frame`은 여러 번 불러도 다음 프레임에 `render_frame` 1회로 합쳐집니다. Compose frame clock(`withFrameNanos`)이 돌고 있으면 그 안에서 실행됩니다.
  - 초당 몇 프레임이 되는지는 창의 프레임 클록이 정합니다(§5.1.1). 요청은 클록에 합쳐질 뿐, 프레임을 새로 만들지 않습니다.
- **프레임 클록이 멈춰 있으면 Renderer가 `render_frame`을 직접 한 번 부릅니다** (2026-10-03 개정, `Draft`). 창이 최소화되거나 가려지거나 앱이 백그라운드로 가면 Compose의 프레임 클록이 멈출 수 있고, 그때 온 요청을 다음 그리기까지 미루면 워커가 낸 결과(FR-36의 알림이 대표적입니다)가 사용자가 창을 보지 않는 동안 나가지 않습니다. 그래서 그 동안 온 `request_frame`에 대해 Renderer는 UI 스레드에 작업 하나를 올리고, 그 안에서 `render_frame`을 한 번 부른 뒤 돌아온 배치를 같은 호출 스택 안에서 적용합니다. 여러 요청이 한 번으로 합쳐지는 것은 같고, `frame_time_nanos`는 프레임 클록과 같은 단조 시계의 현재 값입니다.
  - 바뀌는 것은 Renderer가 호출을 예약하는 방법뿐입니다. 경계 함수, 스레드 간 wake 신호 하나(PR-1), VirtualDom이 UI 스레드에서만 돈다는 규칙은 그대로이고, 새 진입점도 큐도 없습니다.
  - 수용 기준: 창이 최소화되어 프레임 클록이 멈춘 동안 워커가 낸 요청이 1초 안에 `render_frame` 한 번으로 처리되고, 그 배치가 적용됩니다. 클록이 다시 돌면 요청은 이전처럼 클록 안에서 처리됩니다. **(구현됨: `renderer/desktop/src/FrameRequests.kt`, `pr3_a_request_while_the_frame_clock_is_stopped_is_served_within_a_second`, `pr3_a_running_clock_serves_the_request_inside_the_frame`, [leader, 2026-11-21])**
- macOS에서 `compose_rust_renderer_run`은 프로세스 메인 스레드에서 호출해야 합니다(AppKit 요구사항).
- Windows에서 `launch`는 Host가 만든 스레드 하나(`compose-rust-ui`, 스택 64 MB 예약)에서 `compose_rust_renderer_run`을 호출하고, 호출한 스레드는 그 스레드가 끝나기를 기다립니다([leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). Windows 메인 스레드의 스택은 실행 파일의 링크가 정하며 기본 1 MB라서 Compose의 재귀(조합, 측정, 그리기)를 담지 못합니다. Renderer UI 스레드는 여전히 하나이고 Host는 그 스레드에서만 돕니다(PR-1). `launch` 없이 루프를 직접 돌리는 애플리케이션은 스택을 스스로 마련합니다.
  - 수용 기준: Windows에서 1 MB 스택이 담지 못하는 첫 깊이의 트리가 그려지고, 같은 트리가 1 MB 스택에서는 넘칩니다. 그 깊이는 같은 단계가 재서 정합니다(`check-windows-consumer.sh` 3e). **(CI 통과: 2026-11-20 실행 44692946847의 Windows 소비자 잡, [leader, 2026-11-21])**
- Android: Host 워커 스레드는 `request_frame`을 부르기 위해 JavaVM에 **1회 영구 attach**합니다. 호출마다 attach하는 것은 금지합니다. `@FastNative`/`@CriticalNative`는 짧은 호출에만 허용합니다.
- 프레임 예산은 NFR-9를 따릅니다.
- 수용 기준: 여러 번의 `request_frame`이 다음 프레임의 `render_frame` 한 번으로 합쳐집니다(`pr3_frame_request_applies_exactly_one_frame_batch`). **(통과)**
- 수용 기준: 워커의 요청이 Compose의 프레임 클록 안에서 처리됩니다(`pr3_a_frame_request_reaches_the_frame_clock`). **(통과)**
- 수용 기준: 프레임 사이에 놓친 요청이 다음 요청을 삼키지 않습니다(`pr3_a_missed_frame_request_does_not_silence_the_next`). **(통과)**
- 수용 기준: Host의 초기화가 `launch`를 부른 스레드가 아니라 Renderer의 UI 스레드에서 돕니다(`pr3_init_runs_on_a_different_thread_than_launch`). **(통과)**
- Android의 워커 attach는 2026-09-22 에뮬레이터에서 간접 확인했습니다. 스트리밍이 초당 100회 신호를 보내는 동안 화면이 계속 갱신되었고, 호출마다 attach했다면 그 비용이 드러났을 것입니다. 직접 계측은 하지 않았습니다.

기준을 2026-09-22에 적었습니다. 그 전까지 이 항목에는 수용 기준이 없었고, 네 테스트는 그보다 먼저 있었습니다.

### PR-4 배치 버퍼와 인코딩 (`Done`)
원칙: **같은 프로세스 안이므로 직렬화, 복사, 경계 호출 횟수를 최소화합니다.** 버퍼는 큐가 아니라 **한 번의 호출에서 Mutation 여러 개를 넘기는 인자**입니다.

- `#[repr(C)] struct MutationBatch { ptr: *const u8, len: u32, result: i64 }`
  - Host가 소유하는 arena를 가리키며, 프레임마다 재사용합니다.
  - `result`에는 핸들러의 동기 반환값이 들어갑니다.
- **인코딩**: 고정 레이아웃 바이너리로, 제자리에서 읽습니다(zero-copy). 디코드 단계를 두지 않습니다.
  - 레코드: `tag: u16`, `len: u16`, 뒤이어 고정 필드(`node_id: u32` 등)가 오며, 리틀 엔디언이고 4바이트 정렬입니다.
  - 문자열: 같은 arena에 두고 `(offset: u32, len: u32)`로 참조합니다. UTF-8입니다. Renderer는 Compose에 넘기는 시점에만 `String`으로 변환합니다.
  - postcard, bincode, FlatBuffers는 쓰지 않습니다. 레코드 레이아웃과 접근자는 FR-7 코드젠이 생성합니다.
- **이벤트 태그** (Renderer→Host): 입력 이벤트(FR-3), `TextChanged`/`TextSubmitted`/`FocusLost`(FR-5), `RangeRequested`(FR-8), `Lifecycle(Start|Stop)`, `Resync`, `SaveState`/`RestoreState`(선택), `ProtocolError`
- **플랫폼별 메모리 접근**
  - Desktop(GraalVM): `Pointer`로 직접 읽습니다.
  - iOS(Kotlin/Native): `CPointer`로 읽습니다.
  - Android: `NewDirectByteBuffer`로 arena를 감싸서 읽습니다.
  - Web: 공유 linear memory(PR-6)
- 수용 기준: 텍스트 하나를 바꾸는 이벤트 처리에서 경계 호출 2회(`dispatch_event`, `release_batch`), 힙 할당은 Compose `String` 생성 1회 이하

수용 기준 점검(2026-09-22, 디코더 수정 후 재측정):
- **경계 호출 2회: 충족.** `boundary_call_cost.rs`가 C export를 그대로 불러 확인합니다. `dispatch_event`가 돌아온 시점에 diff와 핸들러 반환값이 이미 out 인자에 들어 있고(`pr4_a_text_change_costs_two_boundary_calls`), 바로 뒤에 부른 `render_frame`은 레코드를 하나도 싣지 않으며(`pr4_nothing_is_left_for_a_third_call`), 연속한 키 입력 세 번이 같은 arena에 쓰입니다(`pr4_the_batch_buffer_is_an_argument_and_not_a_queue`). 세 번째 호출이 필요해지면 셋 중 하나가 실패합니다. Host 인코딩 쪽 정상 상태 할당 0회는 `nfr9_boundary_encoding_does_not_allocate`가 지킵니다.
- **Renderer의 힙 할당: 충족.** `BoundaryCostTest`로 JVM 개발 셸에서 실측했습니다. 텍스트 한 번 바뀔 때 글자당 **1.00바이트**, 16글자짜리 레코드 하나에 **96바이트**입니다(고치기 전: 글자당 2.99바이트, 326바이트). arena 크기와도 무관합니다(작은 arena 104바이트, 64KB arena 104바이트).
  - 비용의 내역까지 측정합니다(`pr4_a_text_change_allocates_the_string_and_nothing_else_made_of_it`). 19글자 변경 하나가 104바이트인데, 그중 **40바이트**는 문자열이 없는 같은 모양의 레코드(`SetProp(Bool)`)도 똑같이 내는 `Mutation`과 `PropertyValue` 값이고, 남는 **64바이트**는 같은 텍스트로 `String`을 하나 만드는 비용과 바이트까지 일치합니다(같은 테스트에서 직접 만들어 재어 비교합니다). 즉 텍스트에서 비롯되는 할당은 Compose에 넘기는 `String` 하나뿐이고, 남는 40바이트는 텍스트의 사본이 아니라 인터프리터가 받는 레코드 값입니다.
- 어떻게 고쳤는지: 검증과 생성을 나눴습니다. 둘을 한 번에 하는 방법은 둘 다 쓸 수 없기 때문입니다. `String(bytes, UTF-8)`은 잘못된 UTF-8을 조용히 U+FFFD로 치환하는데 프로토콜은 그것을 `ProtocolError`로 보고해야 하고(`nfr7_non_utf8_string_payload_is_a_protocol_error`), `CharsetDecoder`는 보고는 하지만 텍스트를 `char`로(글자당 2바이트) 한 번 조립한 뒤 `String`으로 다시 옮기며 문자열마다 디코더 하나와 버퍼 뷰 둘을 새로 만듭니다. 그래서 생성된 디코더는 이제 `requireUtf8`로 arena를 제자리에서 훑고(할당 0), 통과한 바이트만 디코더가 들고 키우는 버퍼를 거쳐 `String`을 한 번 만듭니다.
  - 남는 위험은 손으로 쓴 검증기가 플랫폼과 다른 판단을 하는 것입니다. `ProtocolStringTest`가 malformed 18가지(과잉 인코딩, surrogate 반쪽, U+10FFFF 초과, 잘린 시퀀스)를 플랫폼 디코더와 나란히 세워 두어 두 판단이 갈라지면 그 자리에서 드러납니다.
  - `BYTES_PER_CHARACTER_CEILING`은 3.2에서 **1.05**로 내렸습니다. 이제 네 번째 복사가 아니라 두 번째 복사를 막습니다.
- 디코드 시간도 같이 재었습니다(NFR-9). JVM 개발 셸, 20만 회 디코드 9번 중 최선값입니다. 키 입력 한 번 크기(19글자) **45ns**(고치기 전 67ns), 4016글자 **638ns**(669ns), ASCII가 없는 텍스트(한글 30글자) **227ns**(118ns).
  - 긴 ASCII가 한때 1156ns까지 올라갔습니다. 플랫폼 디코더에는 벡터화된 ASCII 경로가 있는데 `ByteBuffer.get` 루프에는 없기 때문입니다. 그래서 검증기는 텍스트가 ASCII인 동안 `Long` 하나씩 읽습니다(여덟 바이트에 상위 비트가 하나도 없으면 여덟 글자가 더 볼 것이 없는 글자입니다). ASCII 바이트를 본 뒤에만 들어가므로 ASCII가 없는 텍스트는 시도 비용을 내지 않습니다.
  - ASCII가 없는 텍스트는 여전히 예전보다 느립니다. 검증한 바이트를 `String`이 다시 디코드하기 때문입니다. 문자열 하나에 110ns이고, 그 대가로 프레임마다 모든 문자열의 사본 두 벌이 사라집니다. GC 정지가 프레임을 깨는 쪽이라 이 교환을 택했습니다.
- 두 기준이 모두 실측으로 충족되어 상태는 `Done`입니다. 할당 수치는 JVM 개발 셸에서 재었고(native image가 컴파일되는 바이트코드와 같은 것), iOS는 같은 생성 파일을 `java.nio` 심으로 컴파일해 같은 디코더를 씁니다.

### PR-5 Android (`Agreed`)
- 호스트 관계: Kotlin Activity가 프로세스와 루프를 소유합니다(`LoopMode::Platform`). Rust는 cdylib입니다. VirtualDom은 PR-3에 따라 UI 스레드에서 돕니다.
- JNI 심: PR-2의 논리 연산에서 jni-rs 기반 심과 Kotlin `external fun` 선언을 코드젠으로 생성합니다. UniFFI(JNA 경유)는 호출당 오버헤드가 커서 쓰지 않습니다.
- 생명주기:
  - Surface 파괴와 config change: Compose만 재구성됩니다. VirtualDom도 노드 테이블도 프로세스에 남으므로, 다시 만들어진 Activity는 같은 테이블을 그대로 그립니다. 경계 호출도 상태 손실도 없고, `Resync`는 이 자리에서 보내지 않습니다.
  - `Resync`는 노드 테이블을 지킬 수 없는 Renderer를 위한 것입니다. Host는 이미 보낸 트리의 사본을 들고 있지 않아서 애플리케이션을 처음부터 다시 만들어 답하며, 그래서 돌아오는 배치의 노드 id는 1부터 다시 시작하고 컴포넌트 상태는 사라집니다. 받는 쪽은 그 배치가 오기 전에 기존 트리와 에셋과 메시지를 먼저 버려야 합니다. 지킬 수 있는 테이블은 지키는 쪽이 언제나 낫습니다.
  - `onStop`/`onStart`: `LifecycleStop`과 `LifecycleStart`를 보냅니다. Host는 그 사이에 도착한 워커의 프레임 요청을 기억만 해 두었다가 시작할 때 한 번 내보내고, 그동안 타이머와 애니메이션은 억제됩니다. `Resumed`/`Paused`/`Destroyed`로 나누지 않습니다. 그리는 일이 실제로 멈추는 경계는 `onStop`이고, `Destroyed`는 프로세스가 사라지는 자리라 Host가 들을 수 없습니다.
    - 다른 플랫폼(iOS, Web)의 생명주기와 앱이 이 상태를 읽는 API는 FR-93이 정합니다.
    - 예외는 알림입니다(FR-36, 2026-10-03, `Draft`). 멈춘 동안 Host의 알림 대기열에 알림이 들어오면 Host는 그 요청을 미루지 않고 내보내고, Renderer는 PR-3의 개정대로 멈춘 클록 밖에서 `render_frame`을 한 번 부릅니다. 알림은 사용자가 화면을 보지 않을 때 나가야 하는 것이기 때문입니다. 타이머와 애니메이션의 억제는 그대로입니다.
  - 프로세스 kill: 메모리 상태는 복원하지 않습니다. 필요하면 `SaveState`로 작은 blob을 `onSaveInstanceState`에 저장합니다.
- 에셋: Android은 렌더러 자신의 SVG 읽개로 SVG를 읽고, 데스크톱 Skia와 같은 규칙을 따릅니다(이슈 #567). 루트의 `width`와 `height`는 SVG의 뜻 그대로 픽셀입니다. `VectorIcon`은 영향이 없습니다. 모양을 그리는 것은 디자인 시스템이기 때문입니다.
- android-activity, NativeActivity, GameActivity 진입점은 쓰지 않습니다. ComposeView와 공존한 사례가 없고 IME 충돌 위험이 있습니다. JavaVM은 `JNI_OnLoad`에서 얻습니다.

#### 5.1 Kotlin이 앱 빌드에 들어가는 방법 (INTENT D11)

데스크톱과 iOS는 Kotlin을 AOT로 굳혀 바이너리 하나로 내보내지만, Android는 ART라 그럴 수 없습니다. Kotlin이 사용자 앱의 Gradle 빌드에 참여해야 하고, 그 경로를 dx가 정해 둡니다.

**크레이트가 Kotlin 소스를 품고, 빌드 스크립트가 Gradle 프로젝트의 `src/main/kotlin`에 풀어놓습니다.**

- dx의 Gradle 템플릿은 `gradle_dependencies` 항목을 `implementation("...")`로 감싸므로 **Maven 좌표만** 받습니다. 크레이트에 AAR을 넣어도 Gradle에 알릴 방법이 없어서, 컴파일된 아티팩트가 아니라 소스를 배포합니다.
- 같은 템플릿이 `sourceSets { main { java.srcDirs("src/main/kotlin", ...) } }`를 선언하므로, 거기 놓인 `.kt`는 사용자 앱과 함께 컴파일됩니다. wry가 Kotlin을 생성해 넣는 것과 같은 경로입니다.
- **Compose와 androidx는 좌표로 선언합니다.** 남의 라이브러리이고 mavenCentral에 이미 있으므로 우리가 배포하지 않습니다.
- **MainActivity는 생성합니다.** dx 템플릿은 패키지를 `dev.dioxus.main`으로 고정하고 앱 id는 `BuildConfig` 별칭에만 씁니다. 정적 파일로 주면 그 치환을 못 받으므로, 빌드 스크립트가 dx가 알려 주는 패키지와 라이브러리 이름으로 만들어냅니다. dx가 생성해 둔 것(wry의 Activity를 상속합니다)을 덮어쓰고, `ComponentActivity`를 상속해 `setContent`로 렌더러를 띄웁니다.
- 수용 기준(M6)에 추가합니다: **4. 사용자가 `Dioxus.toml`에 우리 좌표를 적지 않고도 APK가 빌드됩니다.** Kotlin 소스가 자동으로 들어가고 Maven 의존성이 없어야 통과입니다.
- 수용 기준(M6):
  1. 일반 JNI와 `@FastNative`의 호출당 비용을 실측합니다. 공개 수치(약 115ns, 약 35ns)와 비교해 기록합니다.
  2. M0 화면을 같은 Rust 소스로 띄우고, 초당 100회 추가되는 스트리밍 중 프레임 끊김이 없음을 Macrobenchmark `FrameTimingMetric`으로 확인합니다.
  3. 화면 회전, 다크모드 전환, 홈→복귀, `am kill` 후 복귀에서 크래시가 없습니다.
- 구현 상태(2026-09-22): 경계 심 생성, 생명주기와 `Resync`, Activity 호스팅, cdylib 빌드가 들어왔습니다. 심은 `aarch64-linux-android`로 컴파일되고, cdylib이 내보내는 JNI 심벌은 컴파일된 Kotlin 클래스가 native로 선언한 이름과 정확히 일치합니다.
- **2026-09-23: Android 모듈에서 애플리케이션을 지웠습니다.** `MainActivity.kt`, `AndroidManifest.xml`, 런처 리소스, `jniLibs`, `android/scripts/build-host.sh`, `android_demo` 예제입니다. 모듈은 `lib`가 되어 "Android 툴체인에서 Kotlin이 컴파일된다"만 말합니다. 애플리케이션을 하나 들고 있던 것이 **샘플 APK를 사용자가 밟지 않는 경로로 만들게 한 원인**이었습니다. 두 경로가 있으면 우리는 항상 우리 쪽을 쓰게 되고, 사용자 경로는 깨져도 아무도 모릅니다.
  - `scripts/build-sample-apks.sh`는 이제 `dx build --platform android`를 돕니다. minimal 샘플로 다시 확인했습니다. Activity도 manifest도 없는 상태에서 APK가 나오고 에뮬레이터에서 같은 화면을 그립니다.
  - 크레이트가 실어 나르는 Kotlin에는 Activity도 manifest도 없어야 합니다. `pr5_no_application_of_ours_travels_with_the_renderer`가 그것을 봅니다.
- **수용 기준 3은 2026-09-22 API 36 에뮬레이터에서 통과했습니다.** 화면 회전, 다크모드 전환, 홈에서 복귀는 모두 크래시 없이 **같은 프로세스가 유지**되었고(위 생명주기 항목이 규정한 대로 Compose만 재구성되고 노드 테이블은 남습니다), 백그라운드로 보낸 뒤 `am kill`한 다음 다시 띄운 것도 새 프로세스로 정상 동작했습니다. `FATAL EXCEPTION`은 한 건도 없습니다. 다크모드는 실제로 팔레트가 바뀌는 것까지 화면으로 확인했고, 그 동안 Rust 워커의 스트리밍이 끊기지 않았으므로 워커의 프레임 요청이 JNI 경계를 계속 넘어온다는 것도 같이 확인됩니다.
  - 실기기(2026-11-20, Galaxy Z Flip 4 SM-F721N, chat 샘플, develop): 홈에서 복귀는 같은 프로세스(pid 6326)로 돌아오고, 백그라운드에서 `am kill`한 뒤 다시 띄운 것은 새 프로세스로 화면을 그대로 그립니다. logcat에 `FATAL EXCEPTION`이 없습니다. 화면 회전과 다크모드 전환은 기기 설정을 바꿔야 하므로 실기기에서 하지 않았습니다.
- **이 검증에서 결함이 하나 나왔습니다.** Rust cdylib이 `compose_rust_renderer_run`을 선언하고 있어서 `dlopen`이 실패하고 `onCreate`에서 매번 죽었습니다. 빌드 스크립트가 타깃을 데스크톱과 그 외로만 갈라서 Android를 iOS와 같이 취급했기 때문입니다. iOS는 Xcode가 그 심벌을 실제로 링크하지만 Android의 렌더러는 ART 안의 Kotlin이라 그런 네이티브 심벌이 없습니다. Android는 `JNI_OnLoad`에서 진입점을 설치하므로 브라우저와 같은 갈래입니다. 빌드 스크립트는 테스트로 컴파일되지 않아 이 규칙이 어디에서도 검증되지 않고 있었고, 지금은 테스트가 닿는 모듈로 나와 있습니다.
- **수용 기준 1은 2026-09-22 API 36 에뮬레이터에서 쟀습니다.** 빈 shim을 워밍업 20만 번 뒤 200만 번씩 불러서 전환 비용만 뽑은 값입니다.

  | | 실측 | 공개 수치 |
  |---|---|---|
  | 일반 JNI | 101.08 ns | 약 115 ns |
  | 상태 전환을 건너뛴 호출 | 4.48 ns | 약 35 ns |

  **에뮬레이터 수치이므로 절대값은 실기와 다릅니다.** 일반 JNI는 공개 수치에 가깝지만 `@FastNative` 쪽이 8배 빠르게 나왔고, 이는 호스트 CPU에서 도는 환경이라 상태 전환이 실기보다 싸게 끝난 것으로 봅니다. 실기 측정은 따로 남습니다.
  - **실기 측정(2026-11-20, Galaxy Z Flip 4 SM-F721N, Android 16).** 같은 방법(빈 shim, 워밍업 20만 번 뒤 200만 번씩 다섯 번, 워커 스레드에서)으로 쟀습니다. 워밍업이 끝난 네 번의 값입니다. 숫자는 루프 자체의 비용(호출 없는 같은 루프, 2.24~2.28 ns)을 빼지 않은 값입니다.

    | | 실측(실기) | 에뮬레이터 | 공개 수치 |
    |---|---|---|---|
    | 일반 JNI | 20.11~20.37 ns | 101.08 ns | 약 115 ns |
    | 상태 전환을 건너뛴 호출(`@FastNative`) | 6.52~6.65 ns | 4.48 ns | 약 35 ns |

    APK는 `dx build --release`로 만들었지만 디버그 서명이고 `debuggable`입니다(dx가 Gradle의 debug 변형을 씁니다). debuggable 앱에서 ART는 일부 최적화를 끄므로 출시 빌드의 값은 이보다 작거나 같습니다. 프레임 예산에 대한 결론은 그대로입니다. 프레임당 경계 호출 다섯 번을 일반 JNI로 잡아도 약 0.1µs로, 120Hz 프레임 8.33ms의 0.0012%입니다. 쓴 탐침은 커밋하지 않았습니다(빈 shim 둘과 시간 재는 루프를 `HostBridge.gen.kt`, `boundary_jni.gen.rs`, `ComposeRustRuntime.kt`에 임시로 넣은 것).

  이 수치가 프레임 예산에서 뜻하는 바: 120Hz의 프레임당 8.33ms에 대해 경계 호출은 프레임당 몇 번뿐이고(`RenderFrame` 한 번, 입력이 있으면 `DispatchEvent` 한 번, `ReleaseBatch` 한 번), 다섯 번으로 잡아도 505ns로 예산의 0.006%입니다. 호출당 비용이 아니라 호출 횟수가 문제가 될 자리인데, 배치를 복사하지 않고 오프셋과 길이만 건네는 것과 워커의 프레임 요청이 카운터 하나로 합쳐지는 것이 그 횟수를 눌러 둡니다.

  `@FastNative`가 붙는 것은 `ReleaseBatch`뿐입니다. 이 어노테이션은 스레드를 runnable로 둔 채 호출하므로 그동안 GC가 그 스레드를 멈출 수 없고, `RenderFrame`과 `DispatchEvent`는 안에서 VirtualDom이 도는 호출이라 GC를 붙잡아 두는 대가가 아끼는 100ns보다 비쌉니다.

  **2026-09-23: 측정 하네스는 지웠습니다.** 빈 shim 두 개(`nativeNoop`, `nativeNoopFast`)와 그것을 부르던 `JniCallCost`, 그리고 그것을 띄우던 Activity입니다. 위 수치는 남지만 다시 재려면 하네스를 새로 만들어야 합니다. 벤치마크를 `bridge/`에 둔 탓에 **모든 사용자 APK에 200만 회 루프와 빈 JNI 진입점 두 개가 실려 가고 있었고**, 그 상태로 두는 것이 실기 재측정 편의보다 나쁘다고 판단했습니다. 실기 측정이 필요해지면 그때 애플리케이션 쪽에 하네스를 만듭니다.
- **수용 기준 2는 이 자리에서 잴 수 없습니다(2026-09-22).** 스트리밍 자체는 돕니다. 화면에서 점이 계속 늘어나는 것과 다크모드 전환 내내 멈추지 않는 것을 확인했으므로, 워커의 프레임 요청이 JNI 경계를 계속 넘어온다는 것까지는 압니다. 확인되지 않은 것은 그 프레임이 제때 그려지는지입니다.

  `dumpsys gfxinfo`는 렌더링된 프레임을 0건으로 보고합니다. 창 없는 에뮬레이터에서는 합성이 일어나지 않기 때문입니다. 창을 띄운 에뮬레이터라면 숫자는 나오겠지만, 그것은 호스트 맥의 컴포지터를 잰 값이지 기기의 값이 아닙니다. 끊김이 없다는 주장을 그 숫자로 세우면 측정하지 않은 것을 측정했다고 적는 셈입니다. 이 항목은 기기가 필요합니다.
- **5.1의 수용 기준 4는 2026-09-23 충족했습니다.** `dx build --platform android`로 minimal 샘플의 APK가 나왔고, 에뮬레이터에서 데스크톱과 같은 화면을 그렸습니다. 샘플의 `Dioxus.toml`에는 이 크레이트에 관한 항목이 하나도 없습니다. 의존성에 `dioxus-compose`를 적은 것이 전부입니다.
  - **dx가 알려 주는 것을 읽습니다.** dx는 Android 빌드마다 `WRY_ANDROID_KOTLIN_FILES_OUT_DIR`, `WRY_ANDROID_PACKAGE`, `WRY_ANDROID_LIBRARY`를 내보냅니다. 이름은 wry의 것입니다. dx가 wry의 webview를 띄울 Activity를 생성하라고 주는 값이기 때문입니다. 우리는 Compose로 그리고 webview가 없지만, 세 값이 가리키는 것은 어느 쪽이든 같습니다. 이 빌드가 속한 Gradle 프로젝트, 그 안의 패키지, 그리고 애플리케이션 자신의 cdylib 이름입니다. 이것을 읽는 것이 사용자가 아무것도 적지 않아도 되는 이유입니다.
  - **dx는 한 패키지의 디렉터리를 알려 주고 우리는 열두 패키지를 풉니다.** 그래서 알려 준 디렉터리에서 패키지 성분 수만큼 올라간 곳이 소스 루트입니다. `kotlin`이라는 이름을 찾는 대신 성분을 세는 것은 소스 루트 이름이 다른 프로젝트에서도 맞기 위해서입니다.
  - **Compose는 빌드 스크립트가 생성된 Gradle 파일에 넣습니다.** dx의 `gradle_plugins` 항목은 파일에 닿기 전에 이스케이프되므로 버전이 붙은 플러그인을 적을 방법이 없고, Kotlin 2.0에서 `@Composable`을 컴파일하려면 컴파일러 플러그인이 반드시 필요합니다. 그래서 모듈의 `build.gradle.kts`에는 플러그인과 androidx 좌표를, 루트에는 그 플러그인의 classpath를 더합니다. 버전은 템플릿이 이미 고정해 둔 Kotlin 버전을 읽어서 씁니다. 둘은 같이 릴리스되고 어긋나면 구성 단계에서 거부됩니다. 넣을 것이 없으면 아무것도 쓰지 않으므로 매 빌드가 Gradle을 다시 구성하게 만들지 않습니다. **이것은 dx가 고치는 편이 옳은 자리입니다.** 생성된 파일을 우리가 손보는 것이므로, `gradle_plugins`가 버전을 받게 되면 이 보정은 없어져야 합니다.
  - **생성된 파일은 매 빌드 다시 쓰이므로 `rerun-if-changed`로 걸어 둡니다.** 걸지 않으면 두 번째 빌드에서 빌드 스크립트가 캐시되어 보정이 사라지고, Compose를 하나도 못 찾는 에러가 수십 개 납니다. 실제로 그렇게 한 번 났습니다.
  - **cdylib 이름은 애플리케이션의 것입니다.** 런타임이 `android_demo`를 상수로 들고 있어서 dx가 만든 APK가 `libandroid_demo.so`를 찾다가 죽었습니다. 지금은 생성된 Activity가 `ComposeRustRuntime.load(name)`으로 이름을 넘깁니다.
  - **크레이트의 `MainActivity.kt`와 `AndroidManifest.xml`은 따라가지 않습니다.** 둘 다 이 저장소 자신의 Android 애플리케이션 것이지 렌더러의 것이 아닙니다. 따라가면 남의 프로젝트에 Activity가 둘이 되고 매니페스트가 두 번 선언됩니다.
  - **`ByteBuffer.get(index, array, offset, length)`는 Java 13의 것입니다.** 우리 Amper 모듈은 더 높은 compileSdk로 빌드해서 통과했지만, dx 템플릿의 compileSdk 34에서는 후보가 없다고 거부됩니다. 생성 코드가 버퍼 자신의 position을 거쳐 읽고 되돌려 놓도록 바꿨습니다. `duplicate()`는 배치마다 문자열 수만큼 객체를 만들므로 쓰지 않습니다.
  - **로컬 도구 사슬 메모.** AGP 8.7의 `jlink` 변환은 JDK 25에서 실패합니다. `JAVA_HOME`이 21을 가리켜야 빌드가 끝납니다. 이것은 우리 쪽 문제가 아니라 AGP와 JDK의 조합입니다.
  - `scripts/tests/android-kotlin-travels.test.sh`가 담긴 사본이 렌더러와 같은지와 패키지 목록에 들어 있는지를 봅니다. 사본이 뒤처지면 애플리케이션이 Host보다 낡은 인터프리터를 컴파일하고 핸드셰이크가 거부합니다.
  - **`sample-v0.1.1`의 APK는 이 경로로 만든 것이 아닙니다.** 우리 Amper 모듈(`renderer/android`)에 샘플의 cdylib을 넣어 빌드한 것이고, 그것이 증명하는 것은 Android에서 렌더러와 Host가 동작한다는 것이지 사용자가 겪을 경로가 동작한다는 것은 아닙니다. 다음 샘플 릴리스의 APK는 dx로 만듭니다.

### PR-6 Web 경계 (`Done`)

Rust(wasm32)와 Kotlin/Wasm 모듈을 메모리 공유와 직접 호출로 연결합니다. `LoopMode::Platform`입니다.

**소유자 결정(2026-09-19): "Q7 JS 브릿지 갔다오는건 성능이 느려서 안된다. 직결하도록 해".** 경계 호출은 어느 방향으로도 JS를 거치지 않습니다. 2026-09-20 실험이 Wasm 테이블을 거치는 `call_indirect` 트램펄린으로 이것이 가능함을 보였고, 2026-10-03 재측정(#54, PR #75, `experiments/web-interop/trampoline/`)이 같은 결과를 냈습니다. 이 항목과 INTENT가 한동안 "브라우저에서는 직접 바인딩과 메모리 공유를 함께 가질 수 없다"고 적고 있었던 것은 승인 없이 들어간 서술이었고, 사실도 아니었습니다.

상태는 `Done`입니다. 트램펄린 코드젠(#54 (d), #84)에서 수용 기준 1-7을 2026-11-13에 확인했습니다. 아래 "트램펄린 경로의 검증"을 보십시오.

- **메모리: Kotlin이 소유합니다.** Kotlin/Wasm 모듈이 자기 메모리를 정의해 export하고, Rust가 `--import-memory`로 그 메모리를 가져다 씁니다. 지금의 선택입니다. 이 항목을 쓸 때는 Kotlin/Wasm이 외부 메모리를 import할 길이 없었지만, Kotlin 2.4.20(2.4.20-Beta2부터)은 메모리를 import할 수 있습니다(python-multiplatform이 Emscripten CPython의 메모리를 그렇게 씁니다). 그래서 Kotlin이 소유하는 것은 Kotlin이 강제하는 조건이 아니라 설계로 고른 것입니다. CPython이 메모리를 갖고 Kotlin과 Rust가 둘 다 import하는 세 모듈 배치는 웹에서 Python UI를 다룰 때 python-multiplatform과 함께 설계합니다. PR-4의 arena는 양쪽이 제자리에서 읽습니다. 복사는 없습니다.
- **함수 호출: Renderer에서 Host로 가는 호출은 wasm 트램펄린을 거쳐 직접 갑니다.** 코드젠이 경계 함수마다 `call_indirect` 함수 하나를 담은 작은 wasm 모듈(트램펄린)을 만듭니다. 트램펄린은 `WebAssembly.Table` 하나를 import하고, Kotlin은 경계 함수마다 `@WasmImport`로 트램펄린의 export에 묶입니다. 호출은 wasm `call` 하나와 `call_indirect` 하나이며, 그 사이에 JS 프레임은 없습니다.
- **순환은 테이블이 풉니다.** Rust가 Kotlin의 메모리를 import하므로 Kotlin이 먼저 인스턴스화되어야 하고, 그 시점에 Rust export는 아직 없습니다. Kotlin/Wasm은 테이블을 import로 선언할 수 없지만 그럴 필요가 없습니다. 테이블을 import하는 것은 세 번째 모듈인 트램펄린이고, Kotlin은 그 모듈의 함수를 import할 뿐입니다. 순서는 테이블, 트램펄린, Kotlin(메모리가 생김), Rust(그 메모리를 import), 테이블 슬롯에 Rust export를 넣기입니다. JS는 이 배선에만 나오고 호출 경로에는 없습니다.
- **반대 방향도 직접입니다.** Host가 프레임을 요청하는 `request_frame`은 Rust의 wasm import를 Kotlin이 `@WasmExport`로 내놓은 함수에 그대로 묶습니다. Rust가 나중에 인스턴스화되고 그 시점에 Kotlin export는 이미 있으므로 트램펄린도 필요 없습니다.
- **실측(2026-10-03, M1 Mac mini, macOS 26.5.1, 페이지 로드 7회의 중앙값, 호출당 순수 ns):**

  | 경로 | Safari 26.5 | Chrome 154 (headless shell) |
  |---|---:|---:|
  | Kotlin에서 Rust, 트램펄린 | 4.35 (4.30 .. 4.45) | 7.11 (6.97 .. 7.15) |
  | Kotlin에서 JS를 거쳐 Rust | 12.45 (11.95 .. 12.60) | 25.57 (24.91 .. 25.73) |
  | Rust에서 Kotlin, 직접 import | 1.55 | 2.36 |
  | Rust에서 JS를 거쳐 Kotlin | 12.65 | 13.46 |

  트램펄린은 JS를 거치는 경로보다 Safari에서 약 2.9배, Chrome에서 약 3.6배 빠릅니다. 공유 메모리 확인 네 가지(Rust가 쓴 것을 Kotlin이 읽음, 그 반대, JS가 같은 바이트를 봄, Kotlin 안에서의 왕복)는 두 브라우저의 모든 실행에서 통과했습니다. 2026-09-20의 Safari 측정(트램펄린 5.6ns, JS 경유 13.2ns)도 재현됩니다. 원자료는 `experiments/web-interop/trampoline/results/`에 있습니다.
- **64비트 인자는 그대로 건넙니다.** 호출 경로에 JS가 없으므로 프레임 시각은 `i64` 하나로 넘어가고 `BigInt`가 생길 일이 없습니다.
- 구현 시 주의: Kotlin 메모리는 0페이지로 시작하므로 Rust 인스턴스화 전에 `memory.grow()`를 해야 합니다. Rust의 데이터 세그먼트와 Kotlin `kotlin.wasm.unsafe` 할당자가 같은 주소 공간을 쓰므로 `--global-base`로 영역을 분리합니다.
- **주소 영역을 상수로 못박습니다.** 0부터 `WEB_RUST_REGION_BASE`(4MiB) 미만은 Kotlin `kotlin.wasm.unsafe` 할당자의 것이고, 그 위는 Rust의 데이터와 스택과 힙입니다. Rust는 `--global-base`로 그 자리에 놓입니다. Renderer는 할당자가 준 주소가 경계 아래인지 시작할 때 확인하고, 아니면 경계 호출을 시작하지 않습니다. 두 할당자가 같은 주소를 쓰면 화면이 조용히 틀리는 것으로 끝나므로, 겹침은 자라기 전에 잡아야 합니다.
- 경계 함수 목록은 PR-2 그대로입니다. 여기에 Rust wasm 모듈은 `compose_rust_host_web_start`를 하나 더 export합니다. 경계 연산이 아니라, 라이브러리 로더가 없는 환경에서 Android의 `JNI_OnLoad`가 하던 일(루트 컴포넌트 등록과 RendererApi 설치)을 놓을 자리입니다.
- **`web_start`는 Host가 Renderer에게 빌려주는 블록의 주소를 돌려줍니다.** 앞 16바이트가 `MutationBatch` out 레코드이고, 그 뒤 4KiB가 이벤트 버퍼입니다. Host가 소유하는 이유는 Renderer가 붙잡아 둘 수 없기 때문입니다. `kotlin.wasm.unsafe`의 할당자는 `withScopedMemoryAllocator` 블록 안에서만 살아 있어서, 프레임을 넘겨 쓸 주소를 얻는 방법이 없습니다. 호출마다 스코프를 열면 정상 상태 할당 0회(NFR-9)를 잃습니다. 그래서 두 버퍼는 Rust 영역에 정적으로 놓이고, Renderer는 주소만 기억합니다. 0이 돌아오면 Host가 없는 것이고, Renderer는 경계 호출을 시작하지 않습니다.
- **Host가 페이지에서 받는 시각**(이슈 #630, FR-86, [leader 승인] (darkpyonix leader, 2026-12-28, .scratch/prov/review.md)). 브라우저의 Host는 자기 시계와 시간대가 없으므로, Host wasm 모듈은 페이지에서 가져오기 모듈 `compose_rust_time`의 세 함수를 받습니다: `now_millis`(`Date.now()`), `utc_offset_minutes`(`getTimezoneOffset`), `wake_after`(`setTimeout`으로 프레임을 요청). 생성된 `HostBridge.gen.kt`가 이 세 함수를 줍니다. 페이지에서 Host로만 가고 Renderer로는 건너지 않으며, 경계 호출이 아니므로 PR-2의 경계 함수 목록은 늘지 않습니다.
- **이벤트 버퍼는 자랍니다**(이슈 #583). 4KiB에 들어가지 않는 이벤트가 오면 Renderer는 `compose_rust_host_web_lend_event_buffer(min_len)`을 불러 Host에게서 더 큰 버퍼를 빌립니다. Host는 자기 영역 안에 `min_len` 이상인 버퍼를 두고 그 주소를 돌려주며, 다음 호출 전까지 그 버퍼를 유지합니다. 0이 돌아오면 거절된 것입니다. Renderer는 크기를 두 배씩 키우다가 64MiB에서 멈추고, 그보다 큰 이벤트는 잘라 보내지 않고 거절합니다. 키운 버퍼는 계속 쓰므로 큰 이벤트 하나만 할당하고, 정상 상태 할당 0회(NFR-9)는 그대로입니다. 이 함수는 `web_start`처럼 Web에서만 쓰는 준비 함수이고 경계 연산이 아니므로, PR-2의 경계 함수 목록은 늘지 않습니다. 그래도 Renderer에서 Host로 가는 호출이므로 경계 연산과 같은 트램펄린을 거치며, 경계 연산 슬롯 바로 다음 슬롯에 놓입니다. 이 호출에도 JS가 없습니다. 빌린 주소도 Host 영역 안에 있으므로 "건너는 주소는 모두 Host 영역 안"이라는 규칙은 바뀌지 않습니다.
- **인스턴스화 순서.** 코드젠이 만든 로더 모듈(`compose-rust-host.gen.mjs`)이 테이블을 만들고, 트램펄린을 인스턴스화하고, Rust 모듈을 `compileStreaming`으로 컴파일해 둡니다. Kotlin의 `@WasmImport`가 이 로더를 모듈 이름으로 가리키므로, Kotlin 모듈은 로더가 평가된 뒤에야 인스턴스화됩니다. Kotlin 인스턴스화가 메모리를 만들고, Kotlin `main`이 그 메모리 위에 Rust를 비동기로 인스턴스화하고(`await WebAssembly.instantiate`), Rust가 자기 블록을 올바른 영역에 보고한 경우에만 Rust의 경계 export를 테이블 슬롯에 넣으며, 그 뒤에 첫 화면을 구성합니다. 동기 형태(`new WebAssembly.Instance`)는 Chromium이 메인 스레드에서 8MB가 넘는 모듈에 거부하므로 쓰지 않습니다. [리더, 잠정 2026-11-14, 이슈 #565] 비동기는 시작할 때뿐이고, 경계 호출은 여전히 동기 직접 호출입니다. 슬롯이 비어 있는 동안 경계 호출은 JS 쪽 무엇에도 닿지 않고 trap합니다. Renderer 쪽에 새 진입점은 없습니다.
- 수용 기준(M7):
  1. Kotlin이 정의해 export한 메모리 하나를 Rust가 import하고, 한쪽이 쓴 arena를 다른 쪽이 제자리에서 읽습니다. 복사한 바이트가 없습니다.
  2. 이벤트 하나가 경계 호출 2회로 끝납니다(PR-4와 같은 기준).
  3. 어느 방향의 경계 호출에도 JS 프레임이 없습니다. 생성된 Kotlin 경계 선언은 `@WasmImport`이고 `@JsFun`이 아니며, 호출당 비용을 브라우저에서 실측해 기록합니다.
  4. M0 화면이 데스크톱과 같은 Rust 소스로 브라우저에 뜨고, 클릭이 Rust에 도달하며, Rust의 상태 변경이 화면에 반영됩니다.
  5. 생성된 Kotlin 선언, 생성된 트램펄린과 로더, Rust의 wasm glue가 모두 같은 스키마에서 나옵니다. 손으로 쓴 glue는 없습니다(FR-7).
  6. Web에서 64KiB `ClipboardText`, 32KiB `TextChanged`, 1MiB `IoAnswer`가 그대로 Host에 도착합니다(pr6_an_event_larger_than_the_lent_buffer_arrives_whole).
  7. 64MiB를 넘는 이벤트는 거절되고 아무것도 보내지 않습니다(pr6_an_event_past_the_ceiling_is_refused).

**트램펄린 경로의 검증 (2026-11-13, #84, Apple silicon Mac, HeadlessChrome 149)**

- 코드젠이 경계 Kotlin 선언을 모두 `@WasmImport`로 만들고 `@JsFun`은 `installHost` 하나만 남습니다. 생성 파일은 다시 생성해도 바뀌지 않습니다(`compose-rust/tests/web_boundary.rs` 19건 통과, 수용 기준 3, 5).
- `renderer/web/scripts/test-boundary.sh`(`WebBoundaryTest`)를 세 번 돌려 모두 통과했습니다. 공유 메모리에서 제자리 읽기(기준 1), 클릭이 Host에 닿고 상태 변경이 돌아옴(기준 2, 4), 빌려준 버퍼보다 큰 이벤트(기준 6), 상한을 넘는 이벤트 거절(기준 7)입니다.
- 경계 호출 비용(기준 3): **4.00 / 4.14 / 3.89 ns/call**(200만 회 호출 7세트의 최선값, 3회 측정), 같은 루프를 모듈 안에서 돌린 값 0.40 ns입니다. JS forwarder의 12.15~12.75 ns보다 약 3배 빠릅니다.
- PR #75의 독립 측정(`experiments/web-interop/trampoline/`, Chrome for Testing 149 headless, 7회 중앙값): Kotlin에서 Rust로 6.94 ns(JS 경유 27.06 ns), Rust에서 Kotlin으로 2.33 ns(JS 경유 20.62 ns)입니다.

아래는 JS forwarder를 쓰던 이전 경로의 검증 기록입니다. 수용 기준 1, 2, 4는 그 경로에서 충족되었고 메모리와 인스턴스화 순서는 바뀌지 않았지만, 호출 경로가 바뀌었으므로 트램펄린 코드젠에서 다시 확인합니다(#54).

**이전 경로의 검증 (2026-09-22, JS forwarder, Chrome for Testing 149 / V8, Apple silicon)**

`renderer/web/test/WebBoundaryTest.kt`가 Kotlin/Wasm 테스트 러너가 이미 띄우는
브라우저 안에서 경계를 직접 돕니다. 대상은 실물입니다. 생성된 forwarder, 생성된 wasm 심, 생성된
인스턴스화, 그리고 양쪽이 제자리에서 읽는 `WebAssembly.Memory` 하나입니다. Host는 데스크톱과 같은
Rust 소스(`examples/web_demo.rs`)를 `--import-memory --global-base=4194304 --initial-memory=8388608`로
링크한 것입니다.

```
pr6 forwarder cost: 12.15 ns/call across the boundary, 0.44 ns/call in this module
```

- **수용 기준 1 충족.** 초기 배치가 트리를 만들고 오류 없이 디코드됩니다. 한쪽이 쓴 arena를 다른 쪽이
  제자리에서 읽은 것이고, 복사한 바이트는 없습니다. 링크된 모듈이 메모리를 정의하지 않고 import하는
  것은 `scripts/tests/web-host-imports.test.sh`가 확인합니다.
- **수용 기준 2 충족.** PR-4의 기준은 Host 쪽 `boundary_call_cost.rs`가 지키고, 브라우저에서는
  텍스트 변경과 클릭이 Rust 핸들러에 도달해 바뀐 상태가 배치로 돌아오는 것을 확인했습니다
  (`pr6_a_click_reaches_the_host_and_its_state_change_comes_back`).
- **그때의 수용 기준 3(forwarder 비용 실측).** 경계 호출 **12.15 / 12.29 / 12.75 ns**(3회 측정, 각 200만 회 호출 7세트의
  최선값), 같은 루프를 모듈 안에서 돌린 값 **0.39~0.44 ns**. Safari 26.5의 12.05ns와 같은 자리이므로
  두 번째 엔진에서도 수치가 유지됩니다. 프레임당 경계 호출 3회는 약 37ns이고, 16.7ms 프레임에서
  0.0002%입니다.
- **수용 기준 5 충족.** 생성된 Kotlin 선언, 생성된 forwarder와 인스턴스화, Rust의 wasm 심이 모두
  `BOUNDARY_SCHEMA`와 그 옆의 메모리 상수에서 나옵니다. `compose-rust/tests/web_boundary.rs`가
  체크인된 세 파일이 오늘 생성되는 것과 같은지, forwarder가 인자를 넘기는 것 외에 아무것도 하지
  않는지, 양쪽 인자 개수가 맞는지를 지킵니다.
- **수용 기준 4 충족.** `web/scripts/screenshot.sh`가 페이지를 띄워 사진을 찍습니다. 처음 뜬 화면에
  데스크톱과 같은 트리(`dioxus-compose chat`, `Write a message` 자리표시자, Material 3 `Send` 버튼)가
  그려지고, 필드에 타이핑한 뒤 버튼을 누르면 Rust 핸들러가 signal에 넣은 문장이 필드 위에 새 `Text`로
  나타납니다. 필드의 글자가 남는 것은 D5대로 `TextField`가 uncontrolled이기 때문이며 데스크톱과 같습니다.
  스크립트는 Kotlin 테스트 하네스가 이미 내려받은 Playwright와 브라우저, 툴체인이 들고 있는 Node를
  빌려 쓰므로 디스플레이도 네이티브 빌드도 필요하지 않습니다.
- 남은 확인: 트램펄린 경로에서 `WebBoundaryTest`로 다시 재고 기록합니다(#54). SpiderMonkey 측정은 아직 없습니다.
- CI는 여전히 wasm 테스트를 돌리지 않습니다. 러너가 잘린 skiko 모듈을 받아 브라우저 하네스가 뜨지
  않기 때문이고, 경계 테스트 자체는 이제 의미가 있으므로 그 문제가 풀리면 바로 켤 수 있습니다.

### PR-7 명명 규칙 (`Done`)

**검증 방식에 관하여(2026-09-22):** 대부분은 판단의 문제입니다. 어떤 이름이 Compose나 Dioxus가 썼을 이름인지는 스크립트가 답할 수 없고 검토가 답합니다. 다만 한 조항은 정확하고, 그것은 이상하게 읽히는 데 그치지 않고 남의 빌드를 깨뜨리는 조항입니다. **C로 내보내는 심볼은 모두 `compose_rust_` 접두사를 답니다.** C 심볼은 프로세스 전역이라, 두 라이브러리가 같은 맨이름을 내보내면 둘 다 쓰는 사람에게는 링크 오류입니다.

- 수용 기준: C 익스포트 13개가 전부 접두사를 답니다(`scripts/tests/naming-conventions.test.sh`). **(통과)**
각 언어 생태계의 관례를 따릅니다. 한쪽 관례를 다른 쪽에 억지로 맞추지 않습니다.

| 영역 | 관례 | 예 |
|---|---|---|
| C ABI 심볼 | snake_case, `compose_rust_{host,renderer}_` 접두사, 동사구 | `compose_rust_host_dispatch_event` |
| Rust 공개 API | Dioxus 관례를 따릅니다: `launch`, `LaunchBuilder`, `use_*` 훅, PascalCase 컴포넌트 | `dioxus_compose::launch(app)`, `use_text_field()` |
| Rust 타입 | PascalCase, `#[repr(C)]` 경계 타입은 역할 이름 | `MutationBatch`, `LoopMode`, `HostEvent` |
| rsx 위젯 | Compose 이름을 그대로 씁니다 | `Column`, `Row`, `LazyColumn`, `TextField` |
| rsx 속성과 Modifier | snake_case, Compose 이름을 옮긴 것 | `fill_max_width`, `padding`, `on_click`, `on_value_change` |
| Kotlin 선언 | camelCase 함수, PascalCase 타입, 컴포저블은 PascalCase 명사 | `ComposeRustContent(host)`, `rememberComposeRustHost()`, `HostBridge.dispatchEvent()` |
| Kotlin 생성 코드 | `generated` 패키지, 파일 이름 접미사 `.gen.kt` | `dev.darkpyonix.composerust.protocol` |
| 이벤트/Mutation 태그 | Rust `enum` 변형은 PascalCase, Kotlin `sealed interface` 하위 타입은 같은 이름 | `SetText`, `TextSubmitted` |

- Compose에 같은 개념이 있으면 그 이름을 씁니다(`Modifier`, `Recomposition`, `requestFrame`). 새 이름을 만들지 않습니다.
- Dioxus에 같은 개념이 있으면 Rust 쪽은 Dioxus 이름을 씁니다(`VirtualDom`, `Mutations`, `ElementId`).
- 두 이름이 충돌하면 Rust 쪽은 Dioxus 이름을, Kotlin 쪽은 Compose 이름을 쓰고, 대응 관계를 코드젠 스키마에 기록합니다.
- **2026-10-03(INTENT D2): 위의 Dioxus 관례는 dioxus-compose 층에 적용됩니다.** compose-rust 자신의 작성 API(FR-39)는 Compose의 이름을 Rust 관례로 옮겨 씁니다(`remember`, composable 함수, 상태 객체, effect). 두 층이 같은 개념을 가리킬 때 compose-rust 쪽 이름은 Compose를, dioxus-compose 쪽 이름은 Dioxus를 따릅니다.

### PR-8 macOS 런타임 요건 (`Done`)

**2026-10-03(INTENT D4, NFR-14): 이 항목은 GraalVM native-image(AWT) 경로의 요건입니다.** 배포되는 macOS 렌더러는 이제 Kotlin/Native 정적 라이브러리이고 `java.home`도 `lib/`도 없습니다. 메인 스레드 요건(`RUN_NOT_MAIN_THREAD`)은 AppKit의 요건이므로 두 경로 모두에 적용됩니다.

- 빌드 도구는 Liberica NIK 25 Full입니다(INTENT D9-macOS).
- 배포 레이아웃은 `<root>/lib/` 하나이며 `java.home`은 그 부모입니다. 렌더러는 자기 라이브러리 경로를 dladdr로 얻어 `java.home`, `skiko.library.path`, `skiko.data.path`를 설정합니다.
- `lib/`에 함께 두는 파일: 렌더러 라이브러리, Skia(`libskiko-macos-<arch>.dylib`), `libjawt.dylib` 포워더, `libawt_lwawt.dylib` 자리 채우기.
- `compose_rust_renderer_run`은 프로세스 메인 스레드에서 호출해야 합니다. 아니면 `RUN_NOT_MAIN_THREAD`를 반환합니다.
- 빌드 스크립트는 `lib/static/darwin-*/libawt_lwawt.a`가 없는 설치를 이미지 빌드 시작 전에 거부합니다. 순정 GraalVM과 비 Full NIK을 걸러내기 위한 것입니다.
- 수용 기준
  1. C 호스트가 라이브러리를 링크해 `run`을 호출하면 창이 뜨고, 창을 닫으면 `run`이 0을 반환하며 프로세스가 정상 종료됩니다. **(2026-09-20 통과)**
     근거: `desktop/c/smoke_host.c`가 `run`의 반환값을 프로세스 종료 코드로 옮기고, `desktop/scripts/smoke-test.sh`가 그 호스트를 링크해 실행합니다. `test-native-renderer.yml`의 macOS 잡이 native-image 빌드 뒤에 이 스크립트를 돌리므로, 창이 뜨지 않거나 `run`이 0이 아닌 값을 돌려주면 잡이 실패합니다.
  2. 잘못된 툴체인(`GRAALVM_HOME` 미설정/없는 경로/`native-image` 없음/정적 AWT 아카이브 없음)에서 빌드가 즉시 실패하고 조치 방법을 출력합니다. **(2026-09-20 통과)**
     근거: `scripts/tests/renderer-toolchain.test.sh`가 네 경우를 전부 임시 디렉터리로 재현해 `env.sh`가 1로 끝나고 설치 방법을 출력하는지 확인하고, 올바른 모양의 설치에서는 통과하는지도 함께 확인합니다. `build-native.sh`와 `smoke-test.sh`의 첫 실행문이 `env.sh`를 source하는지도 같은 파일이 봅니다. native-image 툴체인 없이 밀리초 단위로 돌기 때문에 PR마다 도는 `ci.yml`의 `scripts/tests` 루프에 들어 있습니다.

## 5. 비기능 요구사항

| ID | 요구사항 | 수용 기준 | 상태 |
|---|---|---|---|
| NFR-1 | JVM 불필요 | 배포물에 JRE가 없고, `java`가 없는 머신에서 실행됨 | Agreed |
| NFR-2 | 웹뷰는 쓸 때만 | `WebView`(FR-92)와 웹뷰 연결 코드는 Cargo 기능 `webview`(기본 꺼짐)를 켠 앱에만 빌드되고 링크되며, 켠 앱도 웹뷰 라이브러리(WKWebView, WebView2, WebKitGTK)는 첫 `WebView` 노드가 만들어질 때 불러옴(INTENT C1, 소유자 2026-11-27, [leader, 2026-11-29]). 2026-12-04에 옛 NFR-2("코어 웹뷰 불필요")를 이 문장이 한 번에 대신했다([leader, 2026-12-04]). 데스크톱 렌더러 자산은 웹뷰 있음과 없음 두 벌이다(FR-92) | Agreed |
| NFR-3 | 데스크톱 무게 | 빈 창 < 56MB(OS별 지표는 아래), 배포 용량 < 100MB. 측정 기준과 근거는 §5.2. 한도는 56MB 그대로이고, 지표와 상태는 OS별이다 ([leader, 2026-11-22]). **macOS**: 지표 physical footprint. 충족. Kotlin/Native 렌더러의 값은 35.1~39MB이고 `docs/platforms.md`의 "빈 창 하나가 쓰는 메모리"가 적고 있다. **Windows**: 지표 private working set. 충족. +60초 18.8MiB, +10초 19.9MiB. CI 러너의 WARP(소프트웨어 D3D12) 어댑터에서 잰 값이고 실행 45010220308이 근거다. **Linux**: 지표 PSS. CI에서는 판정하지 않음. Xvfb 위의 Mesa 소프트웨어 GL(llvmpipe)에서 +60초 81.1MiB, +10초 82.3MiB이고 실행 45010220308이 근거다. 소프트웨어 GL이 약 40MiB이고 나머지는 중앙값에서 약 41MiB다. 하드웨어 GPU를 쓰는 Linux의 판독은 소유자 항목이다(DarkPyonix/darkpyonix#141) macOS 창이 5초 동안 새로 그릴 것이 없으면 렌더러는 GPU 캐시와 빈 힙을 한 번 돌려준다. 글자 커서의 깜빡임은 그릴 것으로 세지 않는다 ([leader 승인] (darkpyonix leader, 2026-12-26, #1305)). | Agreed |
| NFR-4 | 플랫폼 | macOS, Windows, Linux 데스크톱, iOS, Android, Web(wasm). Android와 Web의 경계는 PR-5, PR-6 참조. **2026-09-22 충족으로 적었던 기록**: 같은 샘플을 macOS와 iOS 시뮬레이터와 Android 에뮬레이터와 Chromium에서 띄워 같은 화면이 나오는 것을 확인했고, Linux와 Windows는 CI가 빌드하고 스모크 테스트를 돌립니다. **2026-11-21에 `Done`에서 `Agreed`로 되돌렸습니다([leader, 2026-11-21]).** 이 기록이 스스로 적듯 Linux와 Windows는 빌드와 스모크 테스트까지이고, 같은 화면을 확인한 기록이 없습니다. 또 macOS의 확인은 데스크톱 렌더러가 Kotlin/Native 정적 렌더러로 바뀌기(NFR-14, 2026-10-04) 전의 렌더러로 한 것입니다 | Agreed |
| NFR-5 | 개발 경험 | Renderer는 JVM 개발 셸에서 hot reload와 `@Preview`로 작업 가능. native-image 빌드는 개발 루프에 필요 없음. 새 머신의 준비 상태를 `scripts/setup-check.sh` 한 번으로 확인 가능 | Agreed |
| NFR-6 | 안정 API만 사용 | `@InternalComposeUiApi`, `@ExperimentalComposeUiApi` 의존을 금지하거나, 쓰더라도 어댑터 한 파일에 격리하고 버전 핀을 둠. **2026-09-22 충족으로 적었던 기록**: 실험 API를 쓰는 파일은 `web/src/main.kt` 하나이고 `@OptIn`이 그 자리에 붙어 있습니다. **2026-11-21에 `Done`에서 `Agreed`로 되돌렸습니다([leader, 2026-11-21]).** 지금 `renderer/desktop/src`에서만 Compose의 실험 또는 내부 API 표시(`@ExperimentalComposeUiApi`, `@ExperimentalTextApi`, `@InternalComposeUiApi`)를 쓰는 파일이 15개이고(2026-11-21에 그 세 이름으로 grep), 어댑터 한 파일에 모여 있지 않습니다. 그래서 2026-09-22의 근거는 더 이상 맞지 않습니다 | Agreed |
| NFR-7 | 크래시 격리 | 프로토콜 오류로 프로세스가 종료되지 않고 `ProtocolError` 이벤트를 보냄 | Agreed |
| NFR-8 | 데스크톱 접근성 | 배포 빌드(2026-10-03부터 AWT 없는 Kotlin/Native 정적 렌더러, NFR-14)의 접근성 트리가 플랫폼 접근성 API(macOS `NSAccessibility`, Linux `AT-SPI2`, Windows `UI Automation`)로 역할, 라벨, 값, 상태, 포커스, 부모·자식 계층과 컨트롤 동작(`AXPress` 등)까지 노출되고, 접근성 동작 호출이 Host 사건으로 이어져 화면을 바꿀 것. smoke test의 종료 코드 0은 근거가 되지 않습니다(접근성을 질의하지 않으므로). 규격과 수용 기준은 §7 (#418, #419) | Agreed |
| NFR-9 | 네이티브 수준 프레임 성능 | §5.1 기준 충족 | Agreed |
| NFR-10 | 렌더러 탐색 경로 | `COMPOSE_RUST_RENDERER_DIR` → 워크스페이스 빌드 결과물 → 버전·타깃별 캐시 → 릴리스 다운로드 순서로 찾음. 규격과 수용 기준은 §5.3. **2026-09-21 충족** | Done |
| NFR-11 | 배포 | 크레이트는 crates.io, 렌더러는 플랫폼별 체크섬 릴리스 아티팩트. 설치는 `Cargo.toml` 한 줄이 전부이고 빌드 스크립트가 아티팩트를 가져옵니다. 규격과 수용 기준은 §5.3 (INTENT D10). **2026-09-21 macOS에서 충족**, Linux는 "Native renderer test" 실행 38823417678의 "One executable on linux-x64"와 "One executable on linux-arm64" 잡이 릴리스 모양의 타르볼로 소비자 크레이트를 빌드해 실행하는 것까지 확인했습니다. Windows는 실행 확인 미완료 | Agreed |
| NFR-12 | 워크트리 빌드 격리 | 워크트리마다 자기 `target/`에 빌드하고, 다른 워크트리의 빌드 디렉터리를 가리키는 설정이 없음. 한 트리에서 컴파일된 codegen 바이너리가 다른 트리에 쓸 수 없음. 규격과 수용 기준은 §5.4 (INTENT D16). **2026-09-22 충족** | Done |
| NFR-13 | Windows 단일 실행 파일 | Windows 렌더러를 Kotlin/Native로 빌드해 앱 실행 파일 하나에 링크함. JVM이 없고, 앱을 빌드하는 사람에게 MinGW를 요구하지 않음. 규격과 수용 기준은 §5.6 (INTENT D18, 2026-10-03 소유자 결정) | Agreed, 진행 중: PR #119(`feature/windows-kotlin-native`)와 그 위의 PR #174가 2026-10-24에 develop에 병합됐습니다. 이슈 #24는 열려 있습니다. Windows는 이 정적 렌더러 하나만 배포합니다(§5.6) |
| NFR-14 | AWT 없는 데스크톱 렌더러가 기본 | 배포되는 데스크톱 렌더러가 AWT도 JVM도 쓰지 않음. macOS와 Linux는 Kotlin/Native 정적 라이브러리, Windows는 NFR-13. 앱이 아무것도 고르지 않아도 이 경로가 나옴. 규격과 수용 기준은 §5.5 (INTENT D4, 2026-10-03 소유자 결정) | Agreed, 진행 중: macOS와 Linux의 기본값은 PR #113(3be2ec74, 2026-10-04 병합)으로 Kotlin/Native 정적 렌더러이고 이슈 #22는 닫혔습니다. Windows의 PR #119, #174는 2026-10-24에 병합됐고, Windows 배포는 Kotlin/Native 정적 렌더러뿐입니다(§5.6). compose-rust가 내는 길은 Kotlin/Native뿐이라는 것이 소유자의 말입니다(2026-10-17) |
| NFR-15 | 데스크톱 애플리케이션은 실행 파일 하나 | compose-rust 애플리케이션이 macOS, Windows, Linux에서 실행 파일 하나이고, 시스템 라이브러리 외에 아무것도 불러오지 않음. 렌더러, Skia, ICU 데이터가 안에 있음. 1.0.0 요구사항. 규격과 수용 기준은 §5.7 (INTENT D17, 2026-10-03 소유자 결정) | Agreed |
| NFR-16 | 렌더러를 스키마 해시로 찾음 | 같은 크레이트 버전에서 스키마가 다른 git 리비전도 빌드됨. 버전 릴리스의 스키마 해시가 크레이트와 다르면 스키마 해시로 게시된 렌더러에서 찾고, 캐시 키는 스키마 해시임. 규격과 수용 기준은 §5.3.8 (소유자 결정, 2026-10-26) | Agreed. 1.0에 들어갑니다(소유자, 2026-11-21). 스키마 해시로 찾는 길이 아직 없고, 캐시는 크레이트 버전으로 나뉩니다(`compose-rust/build/renderer_dir.rs`의 `cached_renderer_dir`, 이슈 #293) |
| NFR-17 | 메모리 안정성 | 같은 화면을 몇 천 프레임 그려도 런타임이 붙들고 있는 메모리가 늘지 않음. 규격과 수용 기준은 §5.8 (소유자 보고, 2026-10-26) | Agreed |

### 5.1 프레임 예산 (NFR-9)

목표는 **같은 화면을 Kotlin/Compose로 직접 작성한 것과 체감 차이가 없는 수준**입니다. 기준은 120Hz 디스플레이(프레임당 8.33ms)입니다.

| 항목 | 기준 (p99, 릴리스 빌드) |
|---|---|
| 기준선 대비 오버헤드 | 같은 화면을 순수 Compose로 만든 기준선 대비 프레임 시간 증가 ≤ 10% |
| Host 처리 (핸들러 + diff + 배치 인코딩) | 일반 상호작용 ≤ 0.5ms, 스트리밍 프레임 ≤ 1ms |
| 경계 호출 1회 비용 | Desktop/iOS ≤ 100ns, Android ≤ 200ns(`@FastNative` 적용 시) |
| 배치 적용 (Renderer 디코드 + 스냅샷 적용) | Mutation 100건당 ≤ 0.3ms |
| 입력 → 화면 반영 | 기준선과 같은 프레임 수. 추가 프레임 지연 0 |
| Host 프레임 빈도 | 연속 애니메이션 중 창 하나의 Host 프레임(`render_frame`) 수가 초당 그 창이 놓인 디스플레이의 주사율과 같다. 창마다 프레임 클록은 하나다(§5.1.1) |
| 정상 상태 할당 | 경계 인코딩(arena 재사용) 0회. Host 전체 경로는 프레임당 200회 이하이고, 같은 상호작용을 반복해도 증가하지 않을 것. Renderer: 변경된 문자열의 `String` 생성 외 할당 0회 |
| 프레임 드랍 | 초당 100회 추가되는 스트리밍 + 스크롤 중 드랍 0 (아이템 1만 개 목록) |

- 모든 수치는 실측으로 확인하고, 측정 환경(기기, OS, 빌드 설정)과 함께 기록합니다. 측정 결과는 `dioxus-compose/benches/baseline.json`에 있습니다.
- 할당은 횟수 자체보다 **증가하지 않는지**가 기준입니다. Dioxus는 diff와 이벤트 처리 과정에서 내부적으로 할당하며(2026-09-20 측정: 클릭당 99회), 이를 0으로 만들려면 Dioxus를 포크해야 합니다. 이 문장은 Dioxus 경로에 대한 것이고, 2026-10-03부터 compose-rust의 자기 런타임(INTENT D2, FR-39)은 Dioxus의 내부 할당에 묶이지 않습니다. 같은 표의 기준이 두 경로 모두에 적용됩니다. Rust에는 GC가 없어 이 할당이 프레임 멈춤으로 이어지지 않습니다. 반복 상호작용에서 할당 수가 늘어나면 누수나 캐시 미작동으로 보고 조사합니다.
- 벤치마크 하네스는 M0에서 함께 만들고, CI에서 회귀를 감시합니다. 기준 초과는 빌드 실패로 처리합니다.
- 개발 빌드에서는 Host 처리가 1ms를 넘는 프레임을 경고로 남깁니다.
- native-image의 GC pause도 프레임 드랍 요인으로 측정합니다. 기준을 넘으면 GC 설정(Serial/Epsilon, 힙 크기) 조정을 SPEC에 기록합니다.
- 접근성은 프레임 예산 안에서 공짜여야 합니다. semantics가 바뀌지 않은 프레임에서 접근성에 드는 UI 스레드 시간은 순수 Compose와 같은 0이고, 트리를 걷지도 비교하지도 않습니다. 규칙과 수용 기준은 §7.3 (#1148, [leader, 2026-12-01]).

### 5.1.1 창마다 프레임 클록 하나 (NFR-9, `Agreed`)

[leader, 2026-12-01]에 합의되었다(#1144).

- **창 하나에 프레임 클록은 하나다.** 그 클록은 플랫폼의 디스플레이 동기 신호다. macOS는 창이
  놓인 디스플레이의 display link, iOS는 `CADisplayLink`, Android는 `Choreographer`, Web은
  `requestAnimationFrame`, Windows는 DXGI/DWM의 vblank, Linux는 버퍼 교환의 vsync다. 창의 Compose
  프레임(장면의 `render`)은 이 클록이 칠 때만 만든다.
- **Host의 프레임 요청은 그 클록에 합쳐진다.** `request_frame`은 다음 클록 틱에 그려질 프레임을
  예약할 뿐, 그 자리에서 프레임을 만들지 않는다. 다음 틱 전에 온 요청은 몇 번이든 그 틱의
  `render_frame` 한 번이 된다(PR-3).
- **두 번째 프레임 원천을 두지 않는다.** 고정 주기 타이머, 이벤트 루프의 매 턴, 다시 그리기
  요청(`needsDisplay`, `InvalidateRect`, `XClearArea` 등)이 클록과 따로 프레임을 만들면 프레임
  원천이 둘이 되고, 애니메이션 중에는 먼저 치는 쪽이 Host를 부른다. macOS Kotlin/Native에서
  60Hz `NSTimer` 턴과 AppKit 다시 그리기가 함께 Host 프레임을 내어, 75Hz 화면에서 초당 94~114
  프레임이 나왔다(#1144). 이벤트 루프와 타이머는 입력과 작업을 처리할 수 있지만, 프레임은
  클록에 요청만 한다.
- **연속 애니메이션 중 Host 프레임 수는 디스플레이 주사율과 같다.** 프레임 하나가 예산을 넘으면
  그보다 적을 수 있고, 많을 수는 없다.
- **크기 조절은 예외가 아니다.** 창 가장자리를 끄는 동안 플랫폼이 그리기를 직접 요구하는 경로
  (`WindowFrames`의 크기 조절 그리기)는 그 틱의 프레임을 그 자리에서 그리는 것이고, 같은 틱에
  또 그리지 않는다.
- **동기 신호가 없는 환경**(헤드리스 CI의 Xvfb, 디스플레이가 없는 세션, 최소화된 창): 플랫폼이
  알려 주는 주사율이 있으면 그 주사율로, 알려 주지 않으면 60Hz로 도는 타이머 하나가 그 창의
  클록이 된다([leader, 2026-12-01]). 클록은 여전히 하나다. 창이 그려지지 않아 클록이 멈추면
  PR-3의 "프레임 클록이 멈춰 있으면" 규칙이 요청을 처리한다.
- **창이 여럿이면 클록도 창마다 하나다.** 각 창은 자기가 놓인 디스플레이의 클록을 따르고, 다른
  디스플레이로 옮겨진 창은 그 디스플레이의 클록으로 바꾼다. 프로세스의 Host 프레임
  구동자(`serveWindowFrames`)는 하나로 공유하지만, 프레임은 창마다 그 창의 주사율로 만든다.
  어느 창도 다른 창의 클록에 맞춰 Host 프레임을 더 받지 않는다([leader, 2026-12-01]).

수용 기준. 측정 방법은 공통이다. Host가 매 `render_frame`에서 다음 프레임을 요청하는 연속
애니메이션 화면을 2초 이상 띄우고, 그 동안의 Host 프레임 수 H와 클록 틱 수 D를 렌더러가 센다.
H는 `render_frame` 호출 수, D는 그 창의 클록 콜백 수다. 상한 H ≤ D는 어느 클록에서나
엄격하다(H > D이면 실패). 실제 디스플레이 클록(macOS Kotlin/Native의 디스플레이 링크, iOS
`CADisplayLink`, Android `Choreographer`, Windows DWM)에서는 0.95·D ≤ H ≤ D다. 대체 클록(헤드리스,
디스플레이 없음)에서는 H ≤ D이고, 실행 동안 모든 창의 H가 0보다 커야 한다. 그래서 프레임을 하나도
받지 못한 창은 실패한다. 대체 클록은 화면 주사가 아니라 시간을 세므로, 거기서 0.95·D 하한은 아무것도
보장하지 않는다([leader, 2026-12-01]). 실제 디스플레이가 있는 실행은 D/초가 그 디스플레이의 주사율과 ±5% 안인
것도 확인하고, 그 수치를 이 항목에 기록한다. 창이 둘이면 창마다 H와 D를 따로 세고 각 창이 같은
판정을 통과해야 한다.

1. macOS Kotlin/Native, 창 하나:
   `nfr9_one_frame_clock_per_window_macos_host_frames_equal_display_ticks`. 타이머 턴과 다시
   그리기가 함께 Host를 부르는 지금 코드에서 실패해야 한다.
2. macOS Kotlin/Native, 창 둘:
   `nfr9_one_frame_clock_per_window_macos_two_windows_do_not_double_host_frames`.
3. Linux Kotlin/Native: `nfr9_one_frame_clock_per_window_linux_host_frames_equal_clock_ticks`.
   CI의 Xvfb에서는 대체 클록(플랫폼이 알려 주는 주사율, 없으면 60Hz 타이머)으로 판정한다.
4. Windows Kotlin/Native: `nfr9_one_frame_clock_per_window_windows_host_frames_equal_clock_ticks`.
5. iOS: `nfr9_one_frame_clock_per_window_ios_host_frames_equal_display_link_ticks`(시뮬레이터).
6. Android: `nfr9_one_frame_clock_per_window_android_host_frames_equal_choreographer_ticks`
   (에뮬레이터).
7. Web: `nfr9_one_frame_clock_per_window_web_host_frames_equal_animation_frames`(Chromium).
8. GraalVM 데스크톱 창(남아 있는 플랫폼만):
   `nfr9_one_frame_clock_per_window_graalvm_<os>_host_frames_equal_clock_ticks`.
9. JVM 개발 셸: `nfr9_one_frame_clock_per_window_devshell_one_host_frame_per_compose_frame`.
   개발 셸은 배포물이 아니므로 Compose 테스트 시계로 프레임 하나에 Host 프레임 하나인지만 본다.
10. 공통 단위 시험: 클록 틱 사이에 요청이 k번(k = 1, 2, 10) 와도 그 틱의 `render_frame`은 한 번이고,
    틱이 없으면 `render_frame`도 없다(멈춘 클록의 250ms 대체 경로는 제외):
    `nfr9_one_frame_clock_per_window_requests_between_ticks_are_one_host_frame`.

### 5.1.2 프레임 단계 시각 (NFR-9, `Agreed`)

[leader, 2026-12-01]에 합의되었다(#1146).

 dioxus-compose의 NFR-9 측정에서 Dioxus 앱은 CPU를 초당 976ms 쓰고 같은 화면의 Compose 앱은
393ms를 쓴다. Host 벤치 밖에서 프레임마다 약 4.5ms가 더 든다. 그 시간이 Renderer의 어느 단계에 있는지
지금은 아무도 볼 수 없다. 이 항목은 그것을 보이게 하는 계측이다. 기능이 아니라 진단 수단이므로 기본은
꺼져 있고, 꺼져 있을 때는 비용이 없다.

#### 켜는 방법

- **Cargo 기능 `frame-phases`** (`compose-rust` 크레이트). 기본 기능에 들어가지 않는다.
- **Renderer 빌드 기능 `framePhases`**. 이 기능으로 빌드한 Renderer만 시각을 잰다. 기능이 꺼진
  Renderer에서 계측 코드는 컴파일 시각 상수(`const val FRAME_PHASES = false`) 뒤에 있어 분기째
  사라진다. 실행 중에 켜고 끄는 환경 변수는 두지 않는다. 런타임 검사 하나도 매 프레임 비용이기
  때문이다.
- `framePhases` 렌더러는 요청할 때만 빌드한다([leader, 2026-12-01], 같은 날 "개발 렌더러 산출물에 늘
  들어 있음"을 바꿈). 릴리스마다 빌드하면 `v*` 릴리스가 개발 렌더러를 승격하지 못하고 Windows 키트 빌드
  시간이 두 배가 되기 때문이다. 얻는 방법은 둘이다. `publish_schema_renderer`와 `windows-static`에 입력
  `frame_phases: true`를 주어 디스패치하면 그 실행이 `framePhases` 렌더러를 `renderer-dev` 릴리스의 자산으로
  올린다. 아니면 `COMPOSE_RUST_FRAME_PHASES=1`로 렌더러를 직접 빌드하고 `COMPOSE_RUST_RENDERER_DIR`로
  가리킨다. 릴리스 빌드(`v*` 태그로 올라가는 렌더러)에서는 늘 꺼져 있다. `frame-phases`를 켠 크레이트는
  빌드 스크립트가 그 개발 렌더러를 고르거나, 직접 빌드한 렌더러를 쓴다. 둘이 어긋나면, 즉 Host는 켜졌는데
  Renderer가 기록 공간을 알려 주지 않으면, Host는 시작할 때 표준 오류에 한 줄로 알리고 API는 빈 결과를
  돌려준다. 프로세스는 멈추지 않는다(NFR-7). 반대로 Renderer만 켜진 경우 Renderer는 기록하지만 Host는
  읽지 않는다.

#### 단계와 경계

한 프레임은 창 하나의 클록 틱 하나다(§5.1.1). 프레임 번호는 그 창의 클록 틱마다 1씩 오른다. 단계는
서로 겹치지 않는 구간으로 정의하고, 안에 들어간 다른 단계의 시간은 빼서 **배타 시간**으로 기록한다.
Host의 `render_frame`이 Compose의 프레임 클록(`withFrameNanos`) 안에서 불리기 때문에, 겹침을 빼지
않으면 같은 시간이 두 번 센다.

| 단계 | 시작 | 끝 | 포함하지 않는 것 |
|---|---|---|---|
| `host` | Renderer가 `compose_rust_host_render_frame` 또는 `compose_rust_host_dispatch_event`를 부르기 직전 | 그 호출이 돌아온 직후 | 그 안에서 Host가 부른 `measure` |
| `apply` | 돌아온 배치의 디코드를 시작할 때 | 배치를 적용한 스냅샷 트랜잭션(`Snapshot.withMutableSnapshot`)이 닫힌 직후 | `host` |
| `measure` | `compose_rust_renderer_measure` 진입 | 결과를 다 쓰고 돌아가기 직전 | 없음 |
| `compose` | 장면의 `render`가 프레임 클록에 프레임을 보낼 때(`frameClock.sendFrame`) | 재구성이 끝나고 첫 레이아웃이 시작되기 직전 | 그 안의 `host`, `apply`, `measure` |
| `layout` | 장면의 첫 `measureAndLayout` 시작 | 그리기 직전의 마지막 `measureAndLayout`과 스냅샷 알림 송신이 끝날 때 | 없음 |
| `draw` | 장면의 `draw(canvas)` 시작 | 그리기 명령이 GPU에 제출된 직후(`flushAndSubmit` 또는 플랫폼의 같은 호출) | 없음 |
| `present` | 제출 직후 | 화면에 버퍼를 넘기는 호출이 돌아왔을 때(`presentDrawable`, `glXSwapBuffers`, DXGI `Present`/`endFrame` 등) | 없음 |

- 단계는 일곱이다([leader, 2026-12-01]). 이슈가 이름 붙인 다섯 단계는 `apply`, `measure`, `layout`,
  `draw`, `present`이고, `host`와 `compose`는 같은 4.5ms를 설명하는 데 빠질 수 없어 함께 둔다. Host 시간을 따로 재지 않으면 Renderer 쪽 합이 무엇과
  비교되는지 알 수 없고, 재구성은 Compose 프레임에서 큰 몫을 차지할 수 있는 단계다.
- 한 프레임 사이에 입력으로 `dispatch_event`가 여러 번 오면, 그 `host`와 `apply`는 다음 틱 프레임의 같은
  단계에 더한다. 호출 수는 `host_calls`에 센다.
- 크기 조절 중 플랫폼이 직접 요구한 그리기(§5.1.1의 크기 조절 예외)도 그 틱의 프레임 하나로 기록한다.
- `present`가 vsync를 기다리는 플랫폼(Windows의 `endFrame`, Linux의 버퍼 교환)에서는 기다린 시간이
  `present`에 들어간다. 이것은 CPU 시간이 아니라 벽시계 시간이다. CPU 시간은 프레임 전체에 대해 하나만
  잰다(시계 절).
- 잴 수 없는 단계는 0으로 두지 않고 그 단계의 "재지 않음" 비트를 세운다([leader, 2026-12-01]). 0은 "쟀고
  0이었다"이다. Web의 `present`(브라우저 합성기)가 그 예다.
- `compose`, `layout`, `draw`의 경계는 장면을 그리는 쪽이 알린다([leader, 2026-12-26]).
  - Renderer가 직접 그리는 창(GraalVM의 세 OS, Kotlin/Native의 Linux와 Windows)에서는 Renderer가
    재구성, 레이아웃, 그리기를 차례로 부르므로 그 자리에서 직접 잰다(`SceneFrames`).
  - 툴킷이 그리는 창(Kotlin/Native의 macOS, iOS, Web)에서는 셋이 포크의 한 호출 안에 있으므로 포크의
    장면 단계 콜백이 알린다. 포크는 셋 각각의 시작과 끝을 부르는 작은 콜백을 두고, Renderer는 그 콜백을
    NFR-6의 어댑터 파일 하나를 통해서만 쓴다([leader, 2026-12-01]). 포크 쪽 작업은 포크 이슈로 따로 낸다.
- **Android는 경계가 다르다.** Android는 포크가 아니라 상위 Jetpack Compose를 쓰므로 장면 콜백이 없다.
  Android의 `layout`, `draw`, `present`는 `Window.addOnFrameMetricsAvailableListener`(API 24+)의 값으로
  채우고, 레코드에 `android_frame_metrics` 비트를 세운다. 아래 대응표와 프레임이 끝난 뒤에 쓰는 규칙은 리더가 정한 것이다([leader, 2026-12-01]). 대응은 다음과 같다.

  | 칸 | FrameMetrics 값 | 위 표와 다른 점 |
  |---|---|---|
  | `compose` | `ANIMATION_DURATION` | Choreographer의 애니메이션 콜백 전체다. 재구성과 그 안의 `host`, `apply`가 모두 든다. 배타 시간은 Renderer가 잰 `host`, `apply`, `measure`를 빼서 만든다 |
  | `layout` | `LAYOUT_MEASURE_DURATION` | 뷰 계층 전체의 측정과 배치다. `AndroidComposeView` 밖의 뷰도 든다 |
  | `draw` | `DRAW_DURATION` + `SYNC_DURATION` | 디스플레이 목록 기록과 RenderThread로의 동기화다. GPU 제출은 들지 않는다 |
  | `present` | `COMMAND_ISSUE_DURATION` + `SWAP_BUFFERS_DURATION` | RenderThread의 시간이다. UI 스레드 시간이 아니다 |

  FrameMetrics는 프레임이 끝난 뒤 다른 스레드로 오므로, Android 레코드는 그 값이 도착한 뒤에 쓴다. 할당
  없이 받기 위해 리스너는 미리 만든 하나를 재사용한다.

#### 시계

- 단조 시계, 나노초. Kotlin/Native와 JVM은 `TimeSource.Monotonic`, Android는 `System.nanoTime()`,
  Web은 `performance.now()`를 나노초로 바꾼 값이다. 기록하는 쪽은 Renderer 하나이므로 Host와 시계를
  맞출 필요가 없다.
- 단계 시간은 단조 시계의 벽시계 시간이다. 그와 별도로 프레임마다 **스레드 CPU 시계를 한 쌍** 읽어
  프레임 전체의 UI 스레드 CPU 시간을 `cpu_nanos`에 둔다. 단계마다 읽지 않는다. 클록 틱 콜백 진입에서
  한 번, 레코드를 쓰기 직전에 한 번이다([leader, 2026-12-01]). Kotlin/Native와 GraalVM은
  `clock_gettime(CLOCK_THREAD_CPUTIME_ID)`(macOS와 iOS도 같은 호출), Windows는 `GetThreadTimes`, Android는
  `SystemClock.currentThreadTimeMillis`가 아닌 `Debug.threadCpuTimeNanos()`, JVM은
  `ThreadMXBean.getCurrentThreadCpuTime()`이다. Web에는 스레드 CPU 시계가 없어 `cpu_nanos`는 0이고 그
  사실은 플랫폼 표에 적는다.
- 레코드의 시각은 프레임 시작(클록 틱 콜백 진입) 기준의 오프셋이 아니라 단계별 **지속 시간**이다.
  프레임 시작 시각 하나만 절대값으로 둔다. 트레이스 파일이 프레임을 시간축에 놓는 데 그것으로 충분하다.

#### 전송: Renderer가 소유한 기록 링, 핸드셰이크로 주소를 알린다

새 경계 진입점은 만들지 않는다(PR-2).

- 링은 Renderer가 소유한다([leader, 2026-12-01]). `framePhases` Renderer는 시작할 때 레코드 1024개짜리
  링 하나(헤더 포함 약 80KB, 120Hz에서 8.5초)를 한 번 할당한다(Kotlin/Native는
  `nativeHeap`, Android는 직접 `ByteBuffer`, Web은 Kotlin/Wasm이 소유한 그 `WebAssembly.Memory` 안,
  GraalVM은 비관리 메모리). 프레임마다 할당하지 않는다.
- 링의 주소와 용량은 **핸드셰이크 레코드**에 실린다(`compose_rust_host_init`의 `handshake` 인자).
  필드는 `frame_phases_ptr: u64`, `frame_phases_capacity: u32`이고, 기능이 꺼진 Renderer는 0, 0을
  보낸다. 필드는 항상 있으므로 기능의 켜짐 여부가 스키마 해시를 바꾸지 않는다. 핸드셰이크 레이아웃이
  바뀌므로 스키마 해시는 이 변경 한 번 움직이고, 그것을 받아들인다([leader, 2026-12-01]).
- Renderer는 프레임의 `present`가 끝난 뒤 그 프레임의 레코드를 링의 다음 칸에 쓰고, 마지막으로 링
  머리의 `written` 카운터를 올린다. 쓰기는 평범한 저장 명령 몇 개다.
- Host는 UI 스레드에서 다음 `render_frame` 진입 때 `written`을 보고 새 칸만 읽는다. Renderer와 Host가
  같은 스레드에서 번갈아 돌기 때문에(PR-1) 잠금도 원자 연산도 필요 없다. Host가 읽지 못한 사이 링이
  한 바퀴를 넘으면 `written`과 용량으로 잃은 수를 알고, `dropped`에 센다.

레코드 레이아웃(코드젠이 생성, 고정 길이, 리틀 엔디언, 80바이트):

```
struct FramePhaseRecord {
    uint64_t frame;          // 그 창의 클록 틱 번호
    uint64_t start_nanos;    // 클록 틱 콜백 진입, 단조 시계
    uint64_t cpu_nanos;      // 프레임 전체의 UI 스레드 CPU 시간(스레드 CPU 시계 읽기 한 쌍)
    uint32_t window_id;      // Window 노드 ID, 단일 창 앱은 0
    uint32_t host_calls;     // 이 프레임에 더한 render_frame + dispatch_event 수
    uint32_t measure_calls;  // 이 프레임의 measure 호출 수
    uint32_t mutations;      // 이 프레임에 적용한 Mutation 수
    uint32_t host_nanos;     // 이하 단계별 배타 시간, 나노초 (u32: 약 4.29초까지)
    uint32_t apply_nanos;
    uint32_t measure_nanos;
    uint32_t compose_nanos;
    uint32_t layout_nanos;
    uint32_t draw_nanos;
    uint32_t present_nanos;
    uint32_t flags;          // bit0: 크기 조절 그리기, bit1: 클록 없이 대체 경로로 그린 프레임,
                             // bit2: Android FrameMetrics 경계,
                             // bit8..bit14: host, apply, measure, compose, layout, draw, present
                             //   순서의 "재지 않음". 선 비트의 *_nanos 값은 의미가 없다
    uint8_t  reserved[8];    // 0으로 채운다. 레코드를 8바이트 경계에 맞추고(72 → 80), 다음 칸을
                             // 레이아웃을 바꾸지 않고 더할 자리로 남긴다([leader, 2026-12-01])
};
struct FramePhaseRing {
    uint64_t written;        // 지금까지 쓴 레코드 수 (단조 증가)
    uint32_t capacity;       // 레코드 칸 수, 1024 고정
    uint32_t record_size;    // 80
    FramePhaseRecord records[capacity];
};
```

#### Host API (Rust, `frame-phases` 기능 아래)

```rust
pub mod frame_phases {
    #[derive(Clone, Copy, Debug, Default)]
    pub struct FramePhases {
        pub frame: u64, pub start_nanos: u64, pub window_id: u32,
        pub host_calls: u32, pub measure_calls: u32, pub mutations: u32,
        pub host: Duration, pub apply: Duration, pub measure: Duration,
        pub compose: Duration, pub layout: Duration, pub draw: Duration, pub present: Duration,
        pub cpu: Duration,
        pub resize_draw: bool, pub fallback_clock: bool, pub android_frame_metrics: bool,
    }
    impl FramePhases {
        /// 그 단계를 이 플랫폼에서 잴 수 없었으면 None. 0과 "재지 않음"을 섞지 않는다.
        pub fn phase(&self, phase: Phase) -> Option<Duration>;
    }
    pub enum Phase { Host, Apply, Measure, Compose, Layout, Draw, Present }
    /// 지금까지 쌓인 단계별 합계, 최댓값, 프레임 수. 할당하지 않는다.
    pub fn totals() -> PhaseTotals;
    /// 마지막으로 읽은 뒤 새로 들어온 프레임 레코드를 넘긴다. UI 스레드 밖에서 부르면 Host가
    /// 복사해 둔 사본을 읽는다. 할당하지 않는다.
    pub fn drain(f: impl FnMut(&FramePhases));
    /// 링이 넘쳐 잃은 레코드 수.
    pub fn dropped() -> u64;
    /// Renderer가 기록 공간을 알려 왔는지. 어긋난 빌드에서 false.
    pub fn available() -> bool;
}
```

- `drain`은 Host 안의 고정 크기 사본 링(용량은 Renderer 링과 같다)에서 읽는다. Host는 `render_frame`
  진입 때 새 칸을 그 사본으로 복사한다. 복사는 레코드 수 × 80바이트의 `memcpy`이고 할당이 없다.
- 기능이 꺼진 크레이트에는 이 모듈이 없다. 쓰는 코드는 `#[cfg(feature = "frame-phases")]` 뒤에 둔다.

#### 트레이스 출력

- 환경 변수 `DXC_FRAME_PHASES_TRACE=<경로>`가 있으면 Host가 Chrome Trace Event 형식(JSON 배열, `ph: "X"`
  완결 이벤트)의 파일을 쓴다. 프레임마다 단계 하나가 이벤트 하나이고, `tid`는 창 ID, `ts`는 마이크로초다.
  Perfetto와 `chrome://tracing`이 그대로 연다.
- 파일 쓰기는 UI 스레드에서 하지 않는다(PR-3). Host의 작업 스레드 하나가 사본 링을 주기적으로(250ms)
  읽어 미리 할당한 버퍼에 형식화하고 쓴다. UI 스레드는 다 쓴 레코드를 고정 크기의 단일 생산자 단일
  소비자 큐로 그 스레드에 넘긴다. 큐는 시작할 때 한 번 할당하고, 쓰는 쪽과 읽는 쪽이 원자 인덱스를 하나씩
  가지며, 잠금이 없고 할당도 없다([leader, 2026-12-01]). Renderer 링에는 잠금이 없다. Host와 Renderer가
  같은 스레드이기 때문이다(PR-1). 큐가 필요한 것은 트레이스 작업 스레드가 다른 스레드이기 때문이다(PR-3).
  큐가 차면 넘친 레코드는 이벤트 대신 `dropped` 카운터 이벤트로 남는다.
- 종료(`compose_rust_host_shutdown`) 때 남은 레코드를 비우고 JSON 배열을 닫는다.
- 환경 변수가 없으면 작업 스레드는 시작하지 않는다. 그 경우에도 `totals()`와 `drain()`은 쓸 수 있다.
- 같은 변수 하나로 끝에 단계별 p50, p99, 평균을 표준 오류에 `frame-phases <phase> p50=<ns> p99=<ns>
  mean=<ns>` 한 줄씩 남긴다. CI 로그와 `baseline.json` 기록이 이 줄을 읽는다.

#### 비용

- **꺼졌을 때 0.** `frame-phases` 없이 빌드한 Host 바이너리에 계측 코드가 없다. `framePhases` 없이 빌드한
  Renderer에는 시계 읽기도 분기도 없다. 핸드셰이크의 두 필드(12바이트)는 시작할 때 한 번 넘는다.
  판정: 기능을 끈 빌드의 Host 벤치(FR-39 `scripts/bench/fr39-baseline.env`)와 §5.1의 프레임 시간이 기능을
  넣기 전 커밋과 측정 오차 안에서 같고, 렌더러 바이너리에 계측 심볼이 없다.
- **켜졌을 때.** 프레임당 단조 시계 읽기 14회 이하, 스레드 CPU 시계 읽기 2회, 80바이트 쓰기 1회. 프레임당 추가 시간 ≤ 5µs(p99,
  120Hz 기준 프레임 예산의 0.06%). 정상 상태 할당은 Host와 Renderer 모두 0회다(링은 시작할 때 한 번만
  할당한다). 트레이스 파일을 쓰는 작업 스레드의 형식화 버퍼도 시작할 때 한 번 할당한다.
- 측정값이 계측 자체의 비용을 포함하지 않도록, 각 단계의 시계 읽기는 단계 경계에서 한 번만 하고 이웃
  단계와 공유한다(한 단계의 끝이 다음 단계의 시작).

#### 수용 기준

1. 형식: `nfr9_frame_phases_record_layout_matches_vectors`. 코드젠이 만든 Rust와 Kotlin의
   `FramePhaseRecord`가 체크인된 프로토콜 벡터와 바이트 단위로 같다.
2. 전송: `nfr9_frame_phases_handshake_carries_ring_address`. `framePhases` Renderer의 핸드셰이크가
   0이 아닌 주소와 용량을 싣고, 끈 Renderer는 0, 0을 싣는다(`FakeHostConnection`과 목 렌더러).
3. 읽기: `nfr9_frame_phases_host_reads_new_records_once`. 가짜 링에 레코드 k개(k = 1, 7, capacity + 3)를
   쓰면 `drain`이 새 레코드를 순서대로 한 번씩 넘기고, 넘친 경우 `dropped`가 정확하다.
4. 어긋난 빌드: `nfr9_frame_phases_unavailable_without_renderer_support`. Host 기능만 켜졌을 때
   `available()`이 false이고, 프로세스가 멈추지 않으며 표준 오류에 한 줄이 남는다.
5. 단계 경계: `nfr9_frame_phases_nested_host_time_is_excluded_from_compose`. `withFrameNanos` 안에서
   불린 `render_frame`이 알려진 시간 동안 머물면, 그 시간은 `host`에 있고 `compose`에는 없다. 같은 꼴로
   `nfr9_frame_phases_measure_inside_host_is_excluded_from_host`.
6. 할당: `nfr9_frame_phases_zero_steady_state_allocation_when_on`. 기능을 켠 Host가 같은 상호작용을
   반복하는 동안 프레임당 할당 수가 기능을 끈 Host와 같다(§5.1의 할당 기준, 할당 계측 테스트).
7. 꺼짐 비용: `nfr9_frame_phases_compiled_out_when_off`. 기능을 끈 Host 라이브러리와 Renderer 산출물에
   계측 심볼(`frame_phases`, `FramePhaseRing`)이 없다(심볼 표 검사).
8. 켜짐 비용: `nfr9_frame_phases_overhead_within_budget`. 연속 애니메이션 화면에서 켠 빌드와 끈 빌드의
   프레임 시간 차이가 p99 ≤ 5µs. 수치를 이 항목에 기록한다.
9. 플랫폼별, 실제 창에서 연속 애니메이션 2초 동안 모든 프레임에 일곱 단계가 다 기록되고(그 플랫폼에서
   잴 수 없는 단계는 "재지 않음" 비트가 서 있고, 잰 단계에는 그 비트가 없다), 레코드 수가 그 창의 클록 틱 수와 같다:
   - `nfr9_frame_phases_macos_records_every_tick` (Kotlin/Native)
   - `nfr9_frame_phases_linux_records_every_tick` (Kotlin/Native, CI는 Xvfb의 대체 클록)
   - `nfr9_frame_phases_windows_records_every_tick` (Kotlin/Native)
   - `nfr9_frame_phases_ios_records_every_tick` (시뮬레이터)
   - `nfr9_frame_phases_android_records_every_tick` (에뮬레이터)
   - `nfr9_frame_phases_web_records_every_tick` (Chromium)
   - `nfr9_frame_phases_graalvm_<os>_records_every_tick` (macOS와 Linux만). GraalVM Windows는 이 목록에서 뺀다. compose-rust가 Rust 앱에 내는 렌더러는 Kotlin/Native뿐이고 GraalVM은 extended 포크의 요구라서, Rust 크레이트는 GraalVM Windows DLL을 링크하지 않으며 그 이미지는 C 스모크 호스트만 쓴다. 트레이스를 쓸 Rust Host가 없으므로 그 경로의 프레임 단계는 재지 않는다([leader, 2026-12-01]).
   - `nfr9_frame_phases_devshell_records_every_frame` (JVM 개발 셸, Compose 테스트 시계)
10. 트레이스: `nfr9_frame_phases_chrome_trace_is_valid_json`. `DXC_FRAME_PHASES_TRACE`로 쓴 파일이 JSON
    배열로 읽히고, 프레임마다 단계 이벤트가 있으며, 종료 때 닫혀 있다.
11. 진단 결과: dioxus-compose의 NFR-9 측정 화면에서 단계별 p50/p99를 재어 이 항목에 기록한다.
    판정은 프레임마다의 비교다. 잰 단계(`present` 제외, vsync 대기가 CPU 시간이 아니므로)의 합과 그
    프레임의 `cpu_nanos`의 차이가 `cpu_nanos`의 10% 안이어야 이 계측이 4.5ms를 설명한다고 본다
    ([leader, 2026-12-01]): `nfr9_frame_phases_sum_matches_frame_cpu_time`.

12. 포크 관찰자: 포크(`extended`)의 장면 단계 콜백 시험이 통과한다(포크 이슈의 시험 목록). 이 저장소에서는
    `nfr9_frame_phases_scene_callback_reaches_adapter`가 어댑터를 거쳐 `compose`, `layout`, `draw`의
    시작과 끝이 순서대로 오는지 본다. Renderer가 직접 그리는 창에서는
    `nfr9_frame_phases_own_window_records_the_scene`이 셋을 각각 잰 값을 본다.
13. Android 경계: `nfr9_frame_phases_android_maps_frame_metrics`. FrameMetrics의 값이 아래 Android 대응표대로
    레코드 칸에 들어가고, Android 레코드에 `android_frame_metrics` 비트가 선다.


### 5.1.3 그리기 무효화 범위 (NFR-9, `Agreed`)

[leader, 2026-12-01] 행 300개 목록에서 막대 하나의 너비만 매 프레임 바뀌는 화면의 그리기 단계가 프레임당 1.96ms이고, 같은 화면의 순수 Compose는 0.57ms다(#1149). 프로필에서 `GraphicsLayer#record`가 `CacheDrawModifierNodeImpl.draw`와 `onDrawBehind`를 거쳐 300행을 모두 다시 기록한다. 스냅샷 읽기 관측 비용(1.26ms 대 0.38ms)도 대부분 여기서 나온다. 이 항목은 바뀐 노드만 다시 그려지도록 정한다.

원인은 셋이다. 둘은 §5.1.4와 같은 원인이고, 고치는 것도 §5.1.4다.
- 부모 `RenderNode`가 자식과 자손의 수정자 목록을 읽는다(가중치, 교차축 내재 크기, 스크롤 자손 검사). 그래서 행 하나의 `SetModifier`가 목록 노드를 다시 구성한다. §5.1.4 규칙 1(키 단위 관찰)이 이것을 없앤다.
- 다시 구성될 때마다 수정자 체인을 새로 만들고, 새 그리기 람다를 가진 `drawWithCache` 요소는 이전 것과 같지 않다고 판정되어 그리기 캐시가 버려지고 그리기가 무효화된다. §5.1.4 규칙 2(값만 바뀌면 체인을 다시 만들지 않음)가 이것을 없앤다.
- 행에 자기 레이어가 없다. 모든 행이 목록이나 가장 가까운 조상의 레이어 하나에 그려지므로, 막대 하나의 배치가 바뀌면 그 레이어가 다시 기록되고 300행의 그리기가 모두 다시 실행된다. 순수 Compose의 `LazyColumn`은 항목마다 레이어를 두어 바뀐 항목 하나만 다시 기록한다. 이것이 이 항목의 고유한 규칙이다.

**용어.**
- 그리는 노드: 자기 그리기가 있는 노드. 배경, 테두리, 글자, 그림, 모양(외곽선, 그림자, 오버레이 포함) 중 하나라도 그린다.
- 다시 기록: 그 노드의 그리기 코드(`drawBehind`, `drawWithCache`의 `onDraw*`, `drawWithContent`, 위젯 자신의 그리기)가 그 프레임에 실행되는 것. 캐시 재생성(`onBuildDrawCache`)과, 부모 레이어가 다시 기록되면서 다시 실행되는 것을 모두 센다.

**규칙 1. 그리는 노드만 자기 레이어를 가진다.** 그리는 노드는 자기 그리기를 자기 레이어(`graphicsLayer`)에 기록한다. 그리는 것이 없는 노드(배치만 하는 `Column`, `Row`, `Box` 등)는 레이어를 만들지 않는다([leader, 2026-12-01]). 그래서 한 노드의 그리기나 배치가 바뀌면 그 노드의 레이어만 다시 기록되고, 부모는 자식 레이어를 다시 그리는 호출만 한다.

**규칙 2. 상한.** 그리기 입력이 바뀌지 않은 노드의 다시 기록은 프레임당 0회다. 바뀐 노드는 프레임당 1회 이하다([leader, 2026-12-01]). 형제가 바뀐 노드 때문에 자리만 옮기면 레이어 위치만 바뀌고 다시 기록은 0회다. 조상은 자기 그리기의 다시 기록(그리기 캐시를 다시 만드는 것)으로 센다. 자식의 크기가 바뀌어 조상의 레이어가 다시 재생되는 것은 허용하고, 그 비용은 규칙 3의 순수 Compose 쌍 대비 1.1배 그리기 시간 상한이 묶는다. 순수 Compose의 `Column`도 같은 재생을 치르기 때문이다([leader, 2026-12-01]).

**규칙 3. 시간 상한.** §5.1.5가 할당 상한을 같은 화면의 순수 Compose 기준선에 대어 정하듯, 그리기 단계 시간도 같은 화면의 순수 Compose 쌍둥이에 대어 정한다. 아래 장면에서 K/N 배포 렌더러의 프레임당 그리기 단계 시간(§5.1.2의 프레임 단계 시각)은 기준선 × 1.1 이하다([leader, 2026-12-01]). 예열 프레임 120개를 버리고 이어지는 600프레임의 p99로 판정한다.

**장면.**
1. `column` (주 장면): 평범한 행 300개를 담은 `Column`. 각 행은 배경이 있는 막대 하나와 글자 하나를 가진다. 컴포넌트가 매 프레임 한 행의 막대 너비를 쓰고, 렌더러는 프레임마다 `SetModifier`(`Width`) 1건을 받는다. #1149에서 잰 dioxus 장면과 같은 모양이다. 기준선은 같은 행을 `Column`에 두고 막대 너비를 `mutableStateOf`로 바꾸는 순수 Compose 화면이다.
2. `lazy_column`: 같은 행 300개를 `LazyColumn`에 둔 장면. 기준선은 같은 `LazyColumn`의 순수 Compose 화면이다.

**세는 방법.** §5.1.4의 시험이 쓰는 `RenderNodeObserver`를 넓힌다. 운영에서는 null이고, null이면 체인에 아무것도 더하지 않는다(할당 0, §5.1.5).
- `onDraw: ((nodeId: Int) -> Unit)?`: 설정되면 `RenderNode`가 노드 체인의 가장 바깥 그리기 자리에 그리기 계수기를 하나 붙인다. 부모 레이어가 다시 기록될 때도 실행되므로, 캐시가 살아 있어도 다시 실행된 그리기를 빠짐없이 센다.
- `onBuildDrawCache: ((nodeId: Int) -> Unit)?`: 체인의 `drawWithCache` 블록이 캐시를 다시 만들 때 부른다. 버려진 캐시를 따로 잡는다.
- 프레임 경계는 `runComposeUiTest`의 `mainClock.advanceTimeByFrame()` 한 번이다. 프레임마다 노드별 횟수를 비우고 판정한다.
- Compose의 `GraphicsLayer.record` 횟수는 데스크톱 시험에서 공개 훅이 없어 쓰지 않는다.

**수용 기준.**
1. `column` 장면 60프레임(예열 2프레임 제외) 동안 프레임마다 바뀐 막대의 다시 기록은 1회 이하이고, 다른 299행과 그 자손의 다시 기록은 0회이고, 목록과 그 조상의 그리기 캐시 재생성은 0회다(레이어 재생은 규칙 2대로 허용). 시험 이름 `nfr9_draw_one_row_width_change_redraws_only_that_row_in_column`.
2. 같은 조건을 `lazy_column` 장면에서 확인한다. 시험 이름 `nfr9_draw_one_row_width_change_redraws_only_that_row_in_lazy_column`.
3. 막대 대신 행의 높이를 바꿔 아래 형제가 움직여도, 움직인 형제의 다시 기록은 0회다. 시험 이름 `nfr9_draw_siblings_moved_by_a_height_change_are_not_redrawn`.
4. 프레임당 다시 기록 노드 수가 N=30과 N=300에서 같다. 시험 이름 `nfr9_draw_redraw_count_does_not_grow_with_row_count`.
5. 렌더러가 재생하는 배경색 애니메이션(FR-41.2)과 Host가 보낸 `Background` 색 변경에서 같은 상한을 지킨다. 시험 이름 `nfr9_draw_colour_change_redraws_only_its_node`.
6. 바뀌지 않은 노드의 `onBuildDrawCache`는 측정 구간 동안 0회다. 시험 이름 `nfr9_draw_unchanged_node_keeps_its_draw_cache`.
7. 그리는 것이 없는 노드는 레이어를 만들지 않는다(그 노드의 체인에 `graphicsLayer`가 없음을 확인). 시험 이름 `nfr9_draw_only_drawing_nodes_get_a_layer`.
8. 규칙 3: `column`과 `lazy_column` 장면에서 K/N 렌더러의 그리기 단계 p99가 기준선 × 1.1 이하다. `scripts/parity/` 하네스가 `parity` 줄로 내고 CI의 시험이 판정한다. 측정값과 환경(기기, OS, 빌드 설정, 기준선 값)을 이 항목에 적는다. 시험 이름 `nfr9_draw_column_matches_compose`, `nfr9_draw_lazy_column_matches_compose`.
9. 상한을 넘으면 CI가 실패한다.

**경로.** 데스크톱(macOS, Linux, Windows), iOS(`ios/src/shared/` 심링크), Android(스테이징한 복사본), 웹이 같은 해석기 파일을 쓰므로 수정은 한 번이고 1~7은 JVM 렌더러 시험으로 한 번 돈다. 8의 시간 판정은 배포되는 K/N 렌더러로 한다.

---

### 5.1.4 Host 속성의 관찰 단위 (NFR-9, `Agreed`)

[leader, 2026-12-01] #1149와 #1150이 같은 원인에서 나온다. Host가 노드 하나의 속성이나 수정자 하나를 바꾸면, 렌더러는 그 노드 전체를 다시 구성하고 수정자 체인 전체를 다시 만든다. `Node.props`는 `mutableStateMapOf`, `Node.modifiers`는 `mutableStateListOf`이고(`NodeTable.kt`), `RenderNode`는 맵과 목록을 통째로 읽는다. 그래서 읽은 단위가 키가 아니라 맵 전체다. 같은 화면을 순수 Compose로 쓰면 값은 `graphicsLayer {}`나 그리기 람다 안에서 읽히고, 재구성은 일어나지 않는다. 측정값은 렌더러 밖 재구성 프레임당 0.35ms, 순수 Compose 0.03ms다(#1150). 이 항목은 프레임마다 바뀌는 Host 값이 그 값을 읽는 곳만 무효화하도록 정한다.

**규칙 1. 키 단위 관찰.**
- `SetProp`(노드, 속성 종류) 하나는 그 노드의 그 속성을 읽은 곳만 무효화한다. 같은 노드의 다른 속성을 읽은 곳, 다른 노드는 무효화하지 않는다.
- `SetModifier`(노드, 슬롯) 하나는 그 노드의 그 슬롯을 읽은 곳만 무효화한다.
- 들어온 값이 지금 값과 같으면(디코드한 레코드의 값이 같으면) 아무것도 쓰지 않는다. 상태 기록도, 무효화도, 할당도 없다. 디코더는 레코드마다 새 객체를 주므로 비교는 참조가 아니라 값으로 한다.
- 노드의 생성, 삭제, 삽입, 이동은 지금처럼 부모의 자식 목록을 무효화한다. 이 규칙은 그것을 바꾸지 않는다.

**규칙 2. 그리기와 배치 단계의 경로.**
- 그리기나 배치에만 영향을 주는 Host 수정자는 값을 상태에 두고 그 상태를 그리기 단계(`drawBehind`, `drawWithContent`)나 레이어 단계(`graphicsLayer {}`), 배치 단계(`offset {}`, 레이아웃 람다 안)에서 읽는다. 값이 바뀌어도 노드는 다시 구성되지 않고, 수정자 체인은 다시 만들어지지 않는다.
- 이 경로를 타는 것: `Alpha`, `Transform`, `Transform3D`, `Offset`, `Background`, `Border`의 색, 글자 색(`Color`).
- 크기를 바꾸는 수정자(`Width`, `Height`, `Size`)는 다시 측정을 일으키지만 다시 구성을 일으키지 않는다. 값은 레이아웃 수정자 노드가 측정 단계에서 읽는다. 너비 애니메이션이 이 경우다.
- FR-41.2가 렌더러가 재생하는 애니메이션에 이미 쓰는 방식(값을 상태에 쓰고 그리기 단계에서 읽음)을 Host가 보낸 값으로 넓히는 것이다.
- 수정자의 **종류**나 **순서**가 바뀌면(슬롯의 태그가 바뀌면) 체인은 다시 만들어진다. 값만 바뀐 경우가 이 경로다.

**수용 기준.**
1. 노드 두 개를 띄우고 첫 노드의 `Text`를 `SetProp`으로 바꾸면, 두 번째 노드의 `RenderNode`는 다시 구성되지 않는다. 첫 노드에서도 그 속성을 읽는 곳만 다시 구성된다(`RenderNodeObserver`로 센다). 시험 이름 `nfr9_host_observation_set_prop_invalidates_only_that_key`.
2. 같은 노드의 `Enabled`를 바꿔도 `Text`만 읽는 곳은 다시 구성되지 않는다. 시험 이름 `nfr9_host_observation_other_keys_of_the_node_are_not_invalidated`.
3. 지금과 같은 값의 `SetProp`과 `SetModifier`를 보내면 재구성이 0회이고, 그 레코드를 적용하는 데 드는 할당이 디코드한 값 객체 말고는 0바이트다(JVM `ThreadMXBean`). 시험 이름 `nfr9_host_observation_equal_value_writes_nothing`.
4. 노드 100개의 `Offset`(또는 `Transform`)을 매 프레임 새 값으로 보내는 600프레임 동안, 렌더러가 만든 `RenderNode`의 재구성이 0회이고 수정자 체인을 다시 만드는 횟수가 0회다. 화면에는 매 프레임 새 위치가 그려진다(픽셀 또는 `boundsInRoot`로 확인). 시험 이름 `nfr9_host_observation_draw_modifiers_do_not_recompose`.
5. `Alpha`, `Background`, `Border` 색, `Color`에 대해 같은 것을 확인한다. 시험 이름 `nfr9_host_observation_paint_modifiers_do_not_recompose`.
6. `Width`를 매 프레임 바꾸는 600프레임 동안 그 노드는 다시 측정되지만 다시 구성되지 않는다. 형제 노드의 측정은 레이아웃이 요구하는 만큼만 일어난다. 시험 이름 `nfr9_host_observation_width_animation_remeasures_without_recomposing`.
7. 슬롯의 수정자 종류가 바뀌면(`Alpha`가 `Offset`으로) 체인이 다시 만들어지고 새 종류가 그려진다. 시험 이름 `nfr9_host_observation_changed_modifier_kind_rebuilds_the_chain`.
8. 데스크톱, iOS, Android, 웹이 같은 해석기 파일을 쓰므로 위 시험은 JVM 렌더러 시험으로 한 번 돈다. K/N 배포 렌더러에서는 §5.1.2의 프레임 단계 시각으로 위 4번 장면의 `compose` 단계 시간이 순수 Compose 기준선과 같은 범위인 것을 재어 이 항목에 적는다.

### 5.1.5 렌더러의 정상 상태 할당 (NFR-9, `Agreed`)

Host의 정상 상태 할당 규칙(경계 인코딩 0회)과 짝이 되는 렌더러의 규칙이다. 렌더러는 GC가 있는 런타임(Kotlin/Native, JVM)에서 돌고, 프레임마다 쌓인 할당은 GC 스레드의 시간과 멈춤으로 돌아온다. 측정값은 연속 애니메이션에서 GC 스레드가 프레임당 3.6ms, 같은 화면의 순수 Compose가 0.2ms다(#1150). 그래서 같은 화면을 순수 Compose로 그린 것보다 더 할당하면 그만큼 프레임 예산을 잃는다.

**규칙.** 연속 애니메이션이 도는 정상 상태에서, 렌더러의 프레임당 할당 바이트는 같은 화면을 순수 Compose로 그리는 기준선의 프레임당 할당 바이트를 넘지 않는다. 허용 오차는 기준선의 10%와 프레임당 1KiB 중 큰 쪽이다([leader, 2026-12-01]). Host가 보낸 문자열이 바뀐 프레임만 그 문자열의 `String` 하나를 더 만들 수 있다(§5.1 표의 기존 예외). 레코드가 0건인 프레임은 정확히 0바이트를 할당한다([leader, 2026-12-01]).

**정상 상태.** 장면을 띄우고 애니메이션을 시작한 뒤 예열 프레임 120개를 버리고, 이어지는 600프레임을 잰다([leader, 2026-12-01]). 측정 구간에는 노드의 생성, 삭제, 이동, 자산 등록이 없고, 각 프레임은 값만 다른 같은 모양의 배치를 받는다.

**장면.** 대상은 Host가 모는 두 장면이다. #1150의 측정이 이 둘에서 나왔고, 어느 쪽도 FR-41.2 재생을 쓰지 않는다([leader, 2026-12-01]).
1. `driven`: 컴포넌트가 매 프레임 Host의 컴포지션을 거쳐 노드의 너비를 쓴다(compose-rust는 Dioxus에 의존하지 않는다. 실제 VirtualDom 경로는 dioxus-compose의 NFR-9 측정이 이 수정 뒤에 다시 잰다, [leader, 2026-12-01]). 렌더러는 프레임마다 `SetModifier`(`Width`)를 받는다. 기준선은 같은 상자의 너비를 `mutableStateOf`로 매 프레임 바꾸는 순수 Compose 화면이다.
2. `css`: CSS transition을 Host가 진행시키고 새 너비를 보낸다. 렌더러가 받는 것은 1과 같은 모양의 배치다. 기준선은 1과 같다.
3. `renderer_played`: FR-41.2 애니메이션 100개(`Alpha`, `Transform`, `Background`)가 도는 화면이다. Host는 프레임마다 불리지 않는다. 기준선은 같은 값을 `rememberInfiniteTransition`으로 그리는 순수 Compose 화면이다. 지금 문제가 되는 경로는 아니지만 회귀를 막으려고 둔다.

**재구성.** 할당과 함께 프레임당 재구성 횟수를 센다. 세 장면 모두에서 렌더러가 만든 `RenderNode`의 재구성은 0회다. 이것은 §5.1.4(Host 속성의 관찰 단위)의 규칙 2가 지켜진 결과이고, 할당 기준을 지키려면 먼저 그것이 필요하다.

**재는 방법.**
- 할당 바이트만 잰다. 시간은 §5.1 표의 다른 행과 §5.1.2가 잰다.
- 측정 구간의 시작과 끝에서 계수기를 읽어 그 차를 프레임 수로 나눈다. 기준선도 같은 하네스, 같은 창 크기, 같은 프레임 수로 잰다.
- **Kotlin/Native(배포 렌더러).** `scripts/parity/`의 측정 하네스가 §5.1.2의 프레임 단계 시각과 같은 기능 플래그로 장면을 띄우고, 수치를 `parity` 줄로 낸다. CI의 시험은 그 줄을 읽어 판정한다([leader, 2026-12-01]). 바이트는 `kotlin.native.runtime.GC`로 얻는다. 구간 앞에서 `GC.collect()`를 부르고, 구간 동안 `GC.autotune = false`와 충분히 큰 `GC.targetHeapBytes`로 수집을 막는다. 구간 뒤 `GC.collect()`가 남긴 `GC.lastGCInfo`의 수집 전 힙 사용량에서 구간 앞 수집 후 힙 사용량을 뺀 것이 구간의 할당 바이트다. 구간 중에 수집이 일어나 `GCInfo.epoch`가 두 번보다 많이 늘었으면 그 측정은 무효이고 다시 잰다. 이 런타임은 모든 스레드의 할당을 함께 세므로 장면에 다른 작업 스레드를 두지 않는다. `kotlin.native.runtime.GC`는 실험 API이므로 NFR-6에 따라 그것을 쓰는 코드를 어댑터 파일 하나에 둔다([leader, 2026-12-01]).
- **JVM 개발 셸.** `com.sun.management.ThreadMXBean.getThreadAllocatedBytes`를 UI 스레드에 대해 구간 앞뒤로 읽는다. `isThreadAllocatedMemoryEnabled`가 false이면 시험은 건너뛰지 않고 실패한다. 이 값으로 할당한 자리를 찾는다(JFR의 할당 표본을 쓰면 호출 위치까지 나온다).
- 판정은 K/N 값으로 한다. 배포되는 것이 K/N이기 때문이다. 두 런타임의 수치와 측정 환경(기기, OS, 빌드 설정, 기준선 값)을 모두 이 항목에 적는다.

**빈 프레임.** 레코드가 0건인 프레임의 할당은 0바이트다. 지금 `serveFrameRequests`(`FrameRequests.kt`)는 프레임마다 `withTimeoutOrNull`로 타임아웃 코루틴과 예약 핸들을 만들고, `TimeSource.Monotonic.markNow()`를 `TimeMark`로 받아 박싱한다. 이 둘을 할당하지 않는 방식으로 바꾼다. 멈춘 클록을 알아채는 방법은 재사용하는 타이머 하나이고, 시각은 `Long` 나노초로 든다. `renderFrame`과 `applyTransaction`도 빈 배치에서 아무것도 할당하지 않는다. 오류 목록을 미리 만들지 않고, 프레임마다 만드는 캡처 람다가 없다.

**수용 기준.**
1. `driven`과 `css` 장면에서 K/N 렌더러의 프레임당 할당 바이트가 기준선 × 1.1과 기준선 + 1KiB 중 큰 값 이하다. 측정값을 이 항목에 적는다. 시험 이름 `nfr9_renderer_allocation_driven_matches_compose`, `nfr9_renderer_allocation_css_matches_compose`.
2. `renderer_played` 장면에서 같은 상한을 지킨다. 시험 이름 `nfr9_renderer_allocation_renderer_played_matches_compose`.
3. JVM 개발 셸에서 같은 세 장면의 UI 스레드 할당이 같은 상한 안이다. 시험 이름은 1과 2의 이름에 `_on_the_jvm`을 붙인다. CI의 렌더러 시험에서 돈다.
4. 레코드가 0건인 배치로 600프레임을 도는 동안 프레임 요청 처리부터 배치 적용 끝까지의 할당이 0바이트다. JVM과 K/N 모두에서 잰다. 시험 이름 `nfr9_renderer_allocation_empty_frame_allocates_nothing`.
5. 600프레임을 두 번 연속 재었을 때 두 번째 구간의 프레임당 할당이 첫 구간보다 늘지 않는다(누수나 캐시 미작동이 없다). 시험 이름 `nfr9_renderer_allocation_does_not_grow_across_runs`.
6. 세 장면의 측정 구간 동안 `RenderNode` 재구성이 0회다(`RenderNodeObserver`로 센다). 시험 이름 `nfr9_renderer_allocation_animation_does_not_recompose_nodes`.
7. 돌고 있는 애니메이션이 없는 노드는 애니메이션 상태를 갖지 않는다. 애니메이션 보관소는 그 노드에 애니메이션이 시작될 때 처음 만든다. 정적인 행 300개 화면은 보관소 0개다([leader, 2026-12-01]). 시험 이름 `nfr9_renderer_allocation_nodes_without_animation_have_no_holder`.
8. 상한을 넘으면 CI가 실패한다. 경고로 두지 않는다.

**하지 않는 것과 그 이유.**
- 애니메이션 장면에서 0바이트를 요구하지 않는다. 순수 Compose도 프레임마다 할당하므로(스냅샷 레코드, 그리기 명령) 0바이트는 Compose를 고쳐야만 지킬 수 있다. 같은 일을 하는 화면끼리 비교하는 것이 공정한 기준이다. 빈 프레임은 Compose가 할 일이 없으므로 0바이트다.
- GC 시간을 기준으로 삼지 않는다. GC 시간은 힙 크기와 수집기 설정에 따라 흔들리고, 할당 바이트는 흔들리지 않는다.

**참고: 측정 요청.** 측정 요청 경로(`Measurement.kt`)는 요청마다 많이 할당한다. 문자열 사본, 캐시 없는 `TextMeasurer`(`cacheSize = 0`)의 문단 배치, 노드 측정마다 재사용하지 않는 서브컴포지션이 그것이다. 다만 대상 장면은 프레임마다 측정 요청을 0회 보내므로([leader, 2026-12-01]) #1150의 원인이 아니다. 측정을 자주 하는 장면에서는 따로 다룰 일이다.

---

### 5.2 메모리 (NFR-3)

**측정 기준은 macOS의 physical footprint입니다.** RSS는 이미지에서 매핑된 깨끗한 페이지까지 세기 때문에 실제 점유량을 과장합니다. 같은 프로세스가 RSS 127MB, footprint 54MB로 두 배 넘게 차이납니다. Activity Monitor의 "메모리" 열이 footprint입니다. 측정은 `desktop/scripts/measure-memory.sh`로 재현합니다.

**현재값 (2026-09-20, macOS 26.5.1, Apple M1, 스모크 테스트 창, 예전 GraalVM 이미지)**

| 영역 | dirty | 정체 |
|---|---|---|
| `MALLOC_SMALL` | 14.0MB | **Skia의 네이티브 할당**. Java 힙이 아닙니다 |
| 그래픽(Metal, 창 서페이스) | 10.0MB | 창 크기에 비례합니다 |
| `IOSurface` | 7.5~9.4MB | 창 서페이스 |
| `__DATA` dirty | 6.0MB | 이미지 힙의 쓰기 페이지 |
| `IOAccelerator` | 4.9MB | 이 중 4.7MB는 회수 가능 |
| 매핑된 파일 | 4.3MB | |
| `untagged (VM_ALLOCATE)` | 2.5MB | **실제 SubstrateVM 힙** |
| 기타 | 약 3.5MB | malloc 메타데이터, 페이지 테이블, 스택 |
| **합계** | **54~56MB** | |

**목표를 45MB에서 56MB로 고쳤습니다.** 45MB는 측정 전에 네이티브 AppKit 앱(20~25MB)을 보고 잡은 숫자였고, 실측으로 근거가 무너졌습니다.

**측정으로 확인된 사실**

1. **SubstrateVM 힙 상한은 footprint를 바꾸지 않습니다.** 기본값(RAM의 80%), 64MB, 24MB에서 `MALLOC_SMALL`이 모두 정확히 14MB입니다. Serial GC의 적응 정책이 이미 실제 사용량에 맞춰 힙을 잡습니다. 5.2가 이전에 이것을 최대 레버로 지목한 것은 틀린 전제였습니다.
2. **14MB는 Skia의 네이티브 할당입니다.** `-R:` 계열 플래그가 닿지 않습니다. 실제 Java 힙은 2.5MB입니다.
3. **로케일과 도달 가능 코드는 footprint에 영향이 없습니다.** 이미지 코드와 읽기 전용 힙은 `__TEXT`(18MB)와 깨끗한 `__DATA`(8.7MB)에 들어가고, footprint는 dirty 페이지만 셉니다. 이 레버들은 디스크 용량(65MB)을 줄이지 resident를 줄이지 않습니다.
4. **`skiko.buffering=DOUBLE`은 JVM에서는 1.9MB를 줄이지만 네이티브 이미지에서는 동작하지 않습니다.** Skiko의 속성 보관 객체가 이미지 빌드 시점에 초기화돼서, 시작 시점에 설정한 값이 너무 늦게 도착합니다. IOSurface가 9408KB로 동일한 것을 측정으로 확인했습니다.

**Windows 실측 (2026-09-23, private working set, `examples/memory_probe`, 예전 GraalVM 이미지)**

지표가 다릅니다. macOS는 physical footprint, Windows는 작업 관리자가 "메모리" 열에 보여 주는
private working set입니다. 직접 빼서 비교할 수 있는 값이 아니지만, **비교가 유리한 쪽이
Windows입니다**: 네이티브 이미지의 코드는 DLL에서 매핑되는 파일 기반 페이지라 private에 잡히지
않으므로, 아래 숫자는 거의 전부 더티 메모리입니다.

| 빈 창 | Windows private ws | macOS footprint |
|---|---|---|
| 400x300 | 136.5MB | 38.5MB |
| 800x600 | 138.7MB | 52.4MB |
| 1600x1200 | 143.5MB | 90.2MB |
| 픽셀 16배에 대한 증가분 | **7MB** | **51.7MB** |

**Windows는 창 크기와 거의 무관합니다.** macOS에서는 서피스가 지배하고 픽셀 수에 선형인데(2배
디스플레이라 더 가파릅니다), Windows는 서피스가 거의 보이지 않고 **고정분이 약 135MB**입니다.
macOS의 고정분은 약 33MB이므로, **100MB가 Windows에만 있고 창을 아무리 줄여도 남습니다.**
50MB 목표에 서피스 최적화는 Windows에서 의미가 없습니다.

내용이 무는 값은 오히려 Windows가 작습니다(버튼 30개에 8.7MB, macOS는 15.6MB). 서피스와 같은
이유로 보입니다.

**어디서 오는지는 아직 확정하지 않았습니다.** 렌더러가 101.6MB(Windows) 대 70.5MB(macOS)이고
그 차이는 Windows에만 있는 `-H:Preserve=module=java.desktop` 하나입니다. 다만 30MB의 크기
차이가 100MB의 더티 메모리를 그대로 설명하지는 않습니다. 후보가 둘입니다.

1. **보존된 모듈의 메타데이터**가 이미지 힙의 가변 객체로 들어갑니다. 가변이면 런타임 더티입니다.
2. **Windows 로더의 재배치.** DLL이 선호 주소에 앉지 못하면 재배치가 적용되고, 재배치가 있는
   페이지는 private이 됩니다. 네이티브 이미지의 힙은 절대 포인터가 많아 재배치 대상이 넓습니다.

둘 다 이미지를 작게 만들라는 같은 방향을 가리킵니다. **2026-09-23에 되돌린 Windows NIK 전환이
파일 개수가 아니라 이 숫자의 레버입니다**(INTENT의 데스크톱 항목 참조). 확정하려면 `Preserve`
없이 빌드한 이미지로 같은 측정을 해야 합니다.

**앱의 아이콘 (macOS)** [leader 승인] (darkpyonix leader, 2026-12-27, #1369): macOS 렌더러는 앱의 아이콘을 한 번만 풀어, Dock이 그리는 가장 큰 크기(한 변 256픽셀)로 한 벌만 둔다. 창이 같은 그림을 그리면 그때 원래 크기로 다시 푼다.

**남은 여지**: 그래픽이 약 22.5MB로 전체의 40%를 넘고 창 크기에 비례합니다. Skia와 그래픽을 합친 약 36.5MB가 Compose/Skia 프로세스의 바닥이며, 시스템 텍스트 스택을 공유하는 AppKit 앱은 지지 않는 비용입니다.

**더 줄이려면 IME 등록 메타데이터를 건드려야 합니다.** `ImeReachabilityFeature`가 패키지 단위로 등록하면서 약 7.8MB의 이미지 힙을 만듭니다. 이것을 좁히는 것이 남은 유일한 큰 레버지만, 실패하면 입력기가 텍스트 필드를 건드리는 순간 프로세스가 죽습니다(§6). **사람이 네이티브 빌드에서 한글을 직접 입력해 확인할 수 있을 때만 시도합니다.**

**Kotlin/Native 빈 창 측정 방법 (Linux, Windows; #59)**

위 표와 Windows 숫자는 GraalVM 네이티브 이미지로 잰 것이다. 지금 데스크톱이 싣는 Kotlin/Native 렌더러의 빈 창은 아래 방법으로 잰다. 이 방법은 보고만 하고 판정하지 않는다. 56MB 목표와 위 표는 그대로 둔다. Kotlin/Native 숫자는 이 방법의 첫 실행 결과로 아래에 OS별로 기록한다(#59).

- **앱**: `compose-rust/tests/fixtures/blank-window`. 800x600dp 창 하나에 창을 채우는 빈 `Box` 하나뿐이다. 내용과 입력이 없으므로 프로세스가 쥔 메모리는 렌더러, 그래픽 서피스, 창의 몫이다.
- **빌드**: 같은 커밋의 릴리스 렌더러에 링크한다. Linux는 `build-linux.sh --release`로 그 자리에서 만들고, Windows는 같은 실행의 `windows-static-renderer-kit`을 받는다.
- **지표**:

| OS | 지표 | 읽는 곳 | 참고값 |
|---|---|---|---|
| Linux (ubuntu-latest, Xvfb) | PSS | `/proc/<pid>/smaps_rollup` | RSS (`/proc/<pid>/status`) |
| Windows (windows-latest) | private working set | `\Process(<name>)\Working Set - Private` 카운터. 읽지 못하면 `PrivateMemorySize64`(private bytes)로 대신하고, 요약에 어느 쪽인지 적는다 | working set |

- **시점과 대표값**: 앱을 3번 띄운다. 매번 시작 후 10초와 60초에 한 번씩 읽고, 띄운 pid로 닫는다. 각 시점마다 3개의 중앙값을 보고하고 최소, 최대를 함께 적는다. 한 번의 실행은 아무 데나 떨어지고, 3개는 가운데가 있는 가장 작은 수이기 때문이다.
- **실행**: 리더가 `ci.yml`을 `suites: memory_report`로 dispatch한다. `all`, `fast`, `measure`에는 들어가지 않는다. 결과는 잡 요약의 표와, 모든 샘플을 담은 `memory-report-linux-x64`, `memory-report-windows-x64` 아티팩트(JSON)다.
- **실패 조건**: 첫 판독 전에 앱이 사라지거나 판독이 하나도 없을 때만 실패한다. 숫자로는 실패하지 않는다. 아무것도 재지 못한 보고가 통과로 읽히면 안 되기 때문이다.
- **한계**: CI 러너에는 그래픽 카드가 없다. Linux는 Xvfb 위의 Mesa 소프트웨어 래스터라이저로, Windows는 Basic Render Driver의 WARP로 100% 배율에서 그린다. 실제 그래픽 드라이버 메모리는 잡히지 않는다. 실제 하드웨어의 200% 분해(#171)는 소유자 확인 항목으로 남는다.

**Kotlin/Native 빈 창 결과 (2026-11-22, #59)**

- **실행**: CI 실행 45010220308 (`ci/targeted-1`, 스위트 `test_compose_from_fork,memory_report`). 잰 커밋은 82236d3e이다. 이 커밋은 PR #989의 머리 2ed7e7a9를 `ci/targeted-1`에 합친 것이다.
- **조건**: `blank-window`, 창 800x600, 3번 띄워 중앙값. 두 잡 "Blank window memory (Linux, x64)"와 "(Windows, x64)"가 모두 성공했다.
- 단위: 이 절의 MiB는 kB를 1024로 나눈 값이다. CI 요약이 계산한 그대로다.

Linux (PSS, Xvfb 위의 Mesa 소프트웨어 GL)

| 시점 | 값 | 중앙값 (MiB) | 최소 (MiB) | 최대 (MiB) |
|---|---|---|---|---|
| +10초 | **PSS** | **82.3** | 82.1 | 92.1 |
| +10초 | RSS (참고) | 108.7 | 108.6 | 118.5 |
| +10초 | PSS anonymous | 28.8 | 28.8 | 32.8 |
| +10초 | PSS file | 52.5 | 52.4 | 58.4 |
| +10초 | Private dirty | 28.8 | 28.8 | 50.6 |
| +60초 | **PSS** | **81.1** | 80.9 | 91.0 |
| +60초 | RSS (참고) | 107.4 | 107.3 | 117.4 |
| +60초 | PSS anonymous | 27.6 | 27.5 | 31.6 |
| +60초 | PSS file | 52.5 | 52.4 | 58.4 |
| +60초 | Private dirty | 27.6 | 27.5 | 31.6 |

Linux PSS 내역. 첫 번째 실행(launch 1)의 +60초 판독이고, `smaps-launch-1.txt`가 그 시점의 가장 큰 매핑 25개를 담는다. 이 실행의 PSS는 93191kB(91.0MiB)로 3번 중 가장 크다. kB는 파일의 값이고 MiB는 kB를 1024로 나눈 값이다.

| 매핑 | PSS (kB) | PSS (MiB) |
|---|---|---|
| libLLVM.so.21.1 | 32310 | 31.6 |
| blank-window 실행 파일 | 21120 | 20.6 |
| `[heap]` | 15636 | 15.3 |
| `[anonymous]` | 9904 | 9.7 |
| libgallium | 8832 | 8.6 |
| 나머지 합계 | 5389 | 5.3 |
| **합계** | **93191** | **91.0** |

libLLVM + libgallium = 41142kB (40.2MiB), launch 1. 둘은 Mesa 소프트웨어 래스터라이저(llvmpipe)의 몫이다. 하드웨어 GPU에서는 없을 수 있으므로 이 값을 Linux 일반의 값으로 읽지 않는다. 중앙값 81.1MiB에서 40.2MiB를 빼면 나머지는 약 41MiB다.

Windows (private working set, WARP)

| 시점 | 값 | 중앙값 (MiB) | 최소 (MiB) | 최대 (MiB) |
|---|---|---|---|---|
| +10초 | **Private working set** | **19.9** | 19.9 | 19.9 |
| +10초 | Working set (참고) | 61.2 | 61.2 | 62.7 |
| +10초 | Private bytes (참고) | 117.4 | 116.6 | 117.4 |
| +60초 | **Private working set** | **18.8** | 18.8 | 18.9 |
| +60초 | Working set (참고) | 60.1 | 60.1 | 61.7 |
| +60초 | Private bytes (참고) | 116.3 | 115.6 | 116.3 |

Windows의 지표는 카운터 `Working Set - Private`에서 읽었다. 같은 지표의 예전 GraalVM 값(138.7MB)은 다른 이미지의 값이므로 이 값과 이어 읽지 않는다. Linux와 Windows의 값은 서로 비교하지 않는다.

### 5.3 렌더러 획득 (NFR-10, NFR-11)

**요구사항: `Cargo.toml`에 `dioxus-compose`를 추가하는 것이 설치의 전부입니다.** 설정할 환경 변수, 손으로 내려받을 파일, 실행할 스크립트가 없습니다. `cargo build`가 렌더러를 확보하고 링크합니다.

#### 5.3.1 아티팩트 규격

| 항목 | 값 |
|---|---|
| 파일 이름 | `compose-rust-renderer-v{crate_version}-{target}.tar.gz` |
| 체크섬 파일 | 같은 이름에 `.sha256`. 내용은 `shasum -a 256` 출력(`<64자리 16진수>  <파일 이름>`) |
| 주소 | `https://github.com/DarkPyonix/dioxus-compose/releases/download/v{crate_version}/{파일 이름}` |
| `{target}` | `macos-aarch64`, `windows-x64`, `linux-x64`, `linux-arm64` |
| 내용 | 아티팩트 루트에 플랫폼별 렌더러 디렉터리. Windows는 `bin/`, 나머지는 `lib/`. 루트의 `schema-hash.txt`에 이 렌더러의 스키마 해시가 들어 있습니다 |
| 스키마 아티팩트 | `compose-rust-renderer-schema-{hash}-{target}.tar.gz`와 `.sha256`. 규격은 5.3.8 |

`{target}`은 Cargo의 타깃 트리플에서 만들되, 아키텍처 표기가 릴리스와 다릅니다. Cargo의 `x86_64`는 `x64`, Linux의 `aarch64`는 `arm64`입니다. macOS만 두 표기가 같습니다.

#### 5.3.2 탐색 순서

1. `COMPOSE_RUST_RENDERER_DIR`. 설정돼 있으면 언제나 이깁니다. 없으면 실패하고, 다음 단계로 넘어가지 않습니다. 직접 빌드한 렌더러를 가리켜 둔 빌드가 조용히 다운로드로 바뀌면 안 됩니다.
2. 워크스페이스 빌드 결과물. 이 저장소의 체크아웃에만 있습니다.
3. 스키마 해시·타깃별 캐시. 있으면 네트워크를 쓰지 않습니다.
4. 버전 릴리스에서 내려받습니다. 그 렌더러의 스키마 해시가 크레이트의 것과 다르면 스키마 해시로 게시된 렌더러에서 내려받습니다(5.3.8). 받은 것은 캐시에 풉니다.

#### 5.3.3 캐시

- 위치는 `target/` 밖입니다. Unix는 `$HOME/.cache/compose-rust/renderer/v{version}/{target}`, Windows는 `%LOCALAPPDATA%\compose-rust\renderer\v{version}\{target}`입니다. `COMPOSE_RUST_CACHE_DIR`로 뿌리를 옮길 수 있습니다(선택이며, 설치에 필요하지 않습니다).
- 키는 스키마 해시와 타깃입니다(5.3.8). 버전은 키가 아닙니다. 같은 버전의 다른 스키마가 같은 항목을 덮어쓰면 안 되기 때문입니다. `cargo clean`을 견디고 프로젝트 사이에서 공유됩니다.
- 내려받은 `.tar.gz`와 `.sha256`은 캐시 뿌리의 `downloads/`에 그대로 둡니다. 이 디렉터리가 오프라인 안내가 가리키는 자리이기도 합니다. 여기에 두 파일을 놓으면 다음 빌드가 네트워크 없이 검증하고 풉니다. 다운로드 경로와 손으로 놓는 경로가 같은 코드라서, 안내한 방법이 실제로 동작하는지 테스트가 확인할 수 있습니다.
- 푸는 매 번 체크섬을 검증합니다. 맞지 않으면 풀지 않고, 받은 값과 기대값을 모두 출력합니다.
- 푸는 작업은 임시 디렉터리에서 하고 마지막에 이름만 바꿉니다. 중간에 끊긴 빌드가 반쯤 풀린 디렉터리를 남기면 다음 빌드가 그것을 캐시 적중으로 읽습니다.

#### 5.3.4 링크된 바이너리가 실제로 실행될 것

크레이트를 의존성으로 추가한 애플리케이션이 링크에 성공하고 실행에 실패하면 설치가 끝난 것이 아닙니다. Cargo는 의존성 빌드 스크립트의 링크 탐색 경로와 링크 라이브러리는 최종 바이너리까지 넘기지만 **링크 인자는 넘기지 않습니다.** rpath가 링크 인자이므로 소비자 바이너리에는 rpath가 없습니다. 그래서 다음 두 가지를 크레이트 안에서 해결합니다(INTENT D12).

- **라이브러리는 자기가 놓인 절대 경로를 자기 이름으로 답니다.** 빌드 스크립트가 렌더러를 확보한 직후, 그 라이브러리가 지금 있는 절대 경로를 라이브러리 자신에게 새깁니다. 소비자 바이너리는 그 절대 경로를 기록하고 로더는 rpath 없이 찾습니다. `COMPOSE_RUST_RENDERER_DIR`, 워크스페이스 빌드 결과물, 캐시, 다운로드 네 경로 모두에 적용하며, 이미 그 이름이면 아무것도 하지 않습니다.
- **`compose_rust_host_*` 심벌의 보존.** 렌더러는 적재된 뒤 이름으로 이 심벌들을 찾습니다. 애플리케이션 코드는 그 이름을 한 번도 쓰지 않으므로 링커가 죽은 코드로 판단해 지웁니다. 지워진 바이너리는 실행 첫 순간에 심벌을 못 찾고 죽습니다. 주소를 담은 `#[used]` static이 죽은 코드 제거의 뿌리 역할을 합니다.

**이 크레이트의 빌드 스크립트는 rpath를 내보내지 않습니다.** 내보내면 이 저장소의 테스트 바이너리와 예제만 rpath로 살아나고, 이름 새기기가 고장나도 소비자 쪽에서만 드러납니다. rpath가 없으면 우리 바이너리가 소비자 바이너리와 같은 방식으로 적재되므로 같은 고장을 같은 자리에서 봅니다. 같은 이유로 `samples/`에는 `build.rs`가 없습니다.

##### 플랫폼별 수단

| 플랫폼 | 파일 안의 이름 | 빌드 스크립트가 하는 일 |
|---|---|---|
| macOS | `LC_ID_DYLIB`. 아티팩트는 `@rpath/libcompose_rust_renderer.dylib`로 나옵니다 | `install_name_tool -id <절대 경로>`. Xcode 명령줄 도구에 들어 있고 Rust 링커가 어차피 필요로 합니다 |
| Linux | `DT_SONAME`. 아티팩트에는 없습니다 | SONAME이 없으면 링커가 연 경로를 그대로 `DT_NEEDED`에 적으므로 할 일이 없습니다. 있으면 푸는 시점에 `.dynamic`에서 그 항목을 들어냅니다. patchelf는 쓰지 않습니다 |
| Windows | 없습니다. DLL은 로더의 탐색 경로로만 찾습니다 | 렌더러 디렉터리를 이름으로 말합니다. 소비자가 그 디렉터리를 `PATH`에 넣거나 안의 파일을 실행 파일 옆에 두어야 합니다 |

Linux 공유 객체에는 `$ORIGIN` 런패스가 붙어 있어 심이 옆에 있는 이미지를 찾습니다. macOS 렌더러는 자기 위치를 `dladdr`로 알아내 옆의 Skia와 AWT 라이브러리를 찾습니다. 그래서 위의 절대 경로는 렌더러가 실제로 풀린 자리여야 하고, 그 아래 배치가 `<루트>/lib/`로 유지되어야 합니다. 라이브러리 파일 하나만 다른 곳에 복사해 두고 그 경로를 이름으로 박으면 링크와 적재는 되지만 첫 프레임에서 Skia를 찾지 못합니다.

**Windows의 자동 해결은 아직 남아 있습니다.** 없애려면 빌드 스크립트가 `bin/`을 실행 파일 옆으로 복사해야 하고, 그러면 프로파일마다 수십 MB가 복사됩니다. **Windows 기계에서 확인할 수 있을 때 결정합니다.** 확인 없이 복사부터 넣으면 검증되지 않은 수십 MB짜리 동작이 모든 빌드에 들어갑니다. 그때까지는 빌드 스크립트가 할 일을 이름으로 말하는 것이 해결입니다.

##### 절대 경로가 지나가는 세 단계

절대 경로는 빌드한 기계의 사실이지 출하물의 사실이 아닙니다. 세 단계의 계약이 각각 다릅니다.

| 단계 | 누가 | 라이브러리 이름 | 지켜야 할 것 |
|---|---|---|---|
| 1. 우리가 배포 | 릴리스 아티팩트를 만드는 쪽 | 상대 이름. macOS는 `@rpath/libcompose_rust_renderer.dylib`, Linux는 SONAME 없음 | 아티팩트는 어디에 풀어도 되어야 합니다. 절대 경로를 박아 배포하면 그 경로가 있는 기계에서만 동작합니다 |
| 2. 소비자의 빌드 | `dioxus-compose`의 빌드 스크립트 | 그 기계에서의 절대 경로 | 이름을 바꾸는 대상은 소비자의 캐시나 작업 트리 안에 있는 사본입니다. 원본 아티팩트(`.tar.gz`)는 건드리지 않으므로 1단계는 그대로 유지됩니다 |
| 3. 소비자가 앱을 출하 | 애플리케이션의 번들러 | 다시 상대 이름. macOS는 `@executable_path/../Frameworks/lib/...`, Linux는 `$ORIGIN/lib` 런패스와 짧은 `DT_NEEDED` | 2단계가 실행 파일에 남긴 절대 경로를 반드시 지워야 합니다. 지우지 않으면 개발자의 홈 디렉터리 경로가 출하된 바이너리에 남고, 다른 기계에서는 적재에 실패합니다 |

3단계에서 렌더러를 어디에 복사하는지는 자유가 아닙니다. 렌더러는 자기가 적재된 디렉터리에서 Skia와 AWT 동반 파일을 찾고, AWT는 그 디렉터리의 부모에 `lib`을 붙인 자리에서 자기 파일을 읽습니다. macOS에서 확인한 결과, 동작하는 배치는 두 가지입니다. 렌더러 파일을 실행 파일 옆에 두는 것과, 렌더러의 `lib` 디렉터리를 통째로 옮기는 것(깊이는 상관없습니다)입니다. 그 둘 중 어느 쪽도 아닌 자리에 파일만 펼쳐 놓으면 안 됩니다. 파일을 `Contents/Frameworks`에 펼친 앱은 시작해서 렌더러까지 적재한 뒤 `Contents/lib/libjawt.dylib`을 찾다가 죽습니다. `Contents/Frameworks/lib`은 동작합니다.

3단계는 애플리케이션이 정하는 일이며 이 프로젝트의 범위 밖입니다. 범위 안의 책임은 3단계가 가능하도록 남겨 두는 것입니다. 2단계는 되돌릴 수 없는 것을 굽지 않습니다. 실행 파일이 기록한 절대 경로는 `otool -L`(macOS)과 `readelf -d`(Linux)로 그대로 읽히고, macOS는 `install_name_tool -change <절대 경로> <상대 이름>`으로, Linux는 `patchelf --replace-needed`와 `--set-rpath '$ORIGIN/lib'`로 바꿀 수 있습니다. 번들러는 앱 개발자가 한 번 준비하는 환경이므로 patchelf를 요구해도 됩니다. 이 저장소의 `scripts/bundle-renderer.sh`가 그 작업을 하고, 샘플 릴리스 워크플로가 샘플을 묶을 때 실제로 그것을 씁니다.


#### 5.3.5 렌더러가 링크되었는지는 기능 플래그가 아니라 빌드 결과가 정한다

`native-renderer`가 켜져 있다고 렌더러가 링크된 것은 아닙니다. docs.rs는 기능을 켠 채 아무것도 링크하지 않습니다. 빌드 스크립트는 렌더러를 실제로 링크했을 때만 `renderer_linked` cfg를 내보내고, Host는 그 cfg로 외부 심벌을 부를지 시끄럽게 실패할지 정합니다. 기능 플래그로 정하면 docs.rs가 만든 바이너리가 있지도 않은 심벌을 부르게 됩니다.

데스크톱이 아닌 타깃은 Cargo가 렌더러를 링크하지 않지만 심벌은 실행 시점에 존재합니다(iOS는 Xcode가 XCFramework를, 웹은 Kotlin/Wasm 모듈이 임포트를 해결합니다). 그쪽도 `renderer_linked`입니다.

#### 5.3.6 실패

| 상황 | 요구되는 동작 |
|---|---|
| 네트워크 없음 | 어떤 파일을 어디에 두면 되는지 이름과 경로로 말합니다. 파일을 그 자리에 두면 다음 빌드가 그것을 씁니다 |
| 해당 타깃의 아티팩트 없음 | 게시된 타깃 목록을 보여줍니다. 404를 그대로 보여주지 않습니다 |
| 체크섬 불일치 | 풀지 않고 실패합니다. 지울 경로를 알려줍니다 |
| 버전 릴리스도 스키마 렌더러도 크레이트의 스키마와 맞지 않음 | 기존 불일치 메시지를 유지하되, 크레이트의 해시와 시도한 각 렌더러의 해시, 시도한 주소를 모두 말합니다 |
| `DOCS_RS` 설정됨 | 내려받지 않고, 렌더러를 링크하지 않고, 빌드는 성공합니다 |
| 렌더러 없이 만들어진 바이너리의 실행 | 조용히 성공하지 않습니다. 무엇이 없는지 표준 오류로 말하고 0이 아닌 상태로 끝냅니다 |

#### 5.3.7 수용 기준

1. 캐시가 이미 있으면 네트워크 접근 없이 빌드가 성공합니다.
2. 체크섬이 맞지 않는 아티팩트는 풀리지 않고 빌드가 실패합니다.
3. 게시되지 않은 타깃은 게시된 목록을 이름으로 말합니다.
4. `COMPOSE_RUST_RENDERER_DIR`은 캐시와 다운로드보다 우선합니다.
5. 렌더러도 mock도 없이 앱을 시작하면 성공을 반환하지 않습니다.
6. 빌드 스크립트가 출력하는 어떤 메시지도 저장소에 없는 파일을 실행하라고 안내하지 않습니다.
7. 비어 있는 캐시에서 실제 다운로드가 동작하고, 걸린 시간과 캐시 크기를 기록합니다.
8. 크레이트에 의존하기만 한 애플리케이션이 빌드되고, 실행되고, 창을 엽니다.
9. **`build.rs`가 없는 소비자 크레이트**가 빌드되고, rpath를 하나도 갖지 않고, 실행됩니다. 이것이 이 절의 회귀 기준입니다. `build.rs`를 가진 샘플로는 확인되지 않습니다.
10. 워크스페이스에서 직접 빌드한 렌더러도 같은 대접을 받습니다. 캐시에서 온 렌더러와 개발용 렌더러의 적재 방식이 다르면 안 됩니다.
11. 번들러를 거친 실행 파일에는 빌드한 기계의 절대 경로가 남아 있지 않습니다.

**2026-09-21 1에서 7까지 충족.** 1에서 6은 `dioxus-compose/tests/renderer_resolution.rs`가 매 실행 확인합니다(5는 렌더러가 정말 없는 빌드에서만 컴파일되므로 `scripts/check.sh`가 `--no-default-features`로 한 번 더 돌립니다). 7은 Apple Silicon Mac에서 캐시를 비우고 측정했습니다: **6.3초, 캐시 119MB**(`.tar.gz` 32MB + 푼 것 86MB). 8은 `cargo build -p sample-calculator`로 확인했습니다. 바이너리가 캐시 절대 경로를 기록했고 창이 열렸습니다.

**2026-09-21 9에서 11까지 macOS에서 충족.** 9는 `scripts/tests/consumer-crate.test.sh`가 확인합니다. `dioxus-compose/tests/fixtures/consumer/`에 `build.rs`가 없는 크레이트가 들어 있고, 스크립트가 그것을 빌드해 rpath 개수가 0인지와 실행이 0으로 끝나는지를 봅니다. cargo 테스트가 아니라 셸 스크립트인 이유는 두 가지입니다. 하나는 cargo 안에서 cargo를 부르는 일이라 같은 `target/`을 쓰면 잠금에서 멈추고, 별도 `target/`을 쓰면 의존성 전체를 한 번 더 빌드하기 때문입니다. 다른 하나는 이 확인이 링크된 실행 파일의 적재 명령을 읽는 일이라 확인 대상이 호스트 플랫폼의 도구(`otool`, `readelf`)이기 때문입니다. CI의 `shell` 잡이 `scripts/tests/*.test.sh`를 모두 돌립니다.

10은 `renderer_resolution.rs`가 워크스페이스 경로와 변수 경로 각각에 대해, 진짜 Mach-O 라이브러리를 만들어 이름이 절대 경로로 바뀌는지 확인합니다. 이미 제 자리 이름을 달고 있는 라이브러리는 쓰기 권한을 뗀 채로 통과해야 하므로, 다시 쓰지 않는다는 것도 같은 방식으로 확인됩니다. 11은 같은 스크립트의 후반부가 확인합니다. 만들어진 실행 파일과 렌더러를 임시 디렉터리로 복사해 `scripts/bundle-renderer.sh`로 상대 이름으로 바꾸고, 기록된 경로에 절대 경로가 남지 않았는지 읽은 뒤, 빌드와 아무 상관 없는 디렉터리에서 실행합니다.

이 절에 손으로 확인한 것은 다음과 같습니다. `build.rs` 없는 소비자 크레이트가 `LC_RPATH` 0개로 빌드되어 실행됐고, 샘플 네 개가 모두 같은 모양으로 빌드됐으며 `sample-calculator`가 창을 열었습니다. 번들한 샘플을 `/tmp` 아래 세 가지 배치(실행 파일 옆, `<루트>/lib`, `Contents/Frameworks/lib`)로 실행해 창이 뜨는 것을 확인했고, `Contents/Frameworks`에 펼친 배치가 실패하는 것도 확인했습니다.

Windows와 Linux는 이 저장소에 실행할 기계가 없어 자동 테스트와 코드 검토까지만 확인했습니다. Linux 쪽 판단은 게시된 `.so`의 ELF 헤더를 읽어 SONAME이 없고 런패스가 `$ORIGIN`임을 확인한 것이 근거이고, SONAME을 지우는 편집 자체는 손으로 만든 ELF 픽스처로 `renderer_resolution.rs`가 확인합니다. `scripts/tests/consumer-crate.test.sh`는 두 플랫폼에서 같은 검사를 하도록 쓰여 있으므로, Linux 확인의 다음 단계는 CI의 `shell` 잡이 그것을 돌리는 것입니다.

#### 5.3.8 스키마 해시로 찾기 (NFR-16)

**배경.** 크레이트 버전은 릴리스 사이에서 같은 채로 스키마가 바뀝니다. 릴리스 뒤의 git 리비전을 고정한 소비자(예: dioxus-compose의 `d820585`, 크레이트 0.0.2, 스키마 `0x2106ffd038ad189b`)가 버전만으로 렌더러를 고르면 v0.0.2 렌더러(스키마 `0x284215b3caced78f`)를 받아 `check_schema_agreement`에서 죽습니다. 맞는 렌더러가 어디에도 없으므로 소비자가 빌드할 방법이 없습니다(#293).

**정한 것 (Agreed, 소유자 결정 2026-10-26).**

1. **해시 표기.** `{hash}`는 `compose-rust/schema-hash.txt`의 값에서 `0x`를 떼고 소문자 16진수 16자리로 씁니다(예: `62b9a55ed371acad`). 접두사 없는 쪽이 파일 이름에 안전하기 때문입니다(소유자 결정). 로그와 오류 메시지에는 `0x`를 붙여 `schema-hash.txt`와 같은 모양으로 찍습니다.
2. **스키마 아티팩트.** 파일 이름은 `compose-rust-renderer-schema-{hash}-{tree}-{target}.tar.gz`와 `.sha256`입니다. `{tree}`는 그 렌더러를 빌드한 `renderer/` 트리의 git 트리 해시 앞 12자리(소문자 16진수)이며, 크레이트 옆 `compose-rust/renderer-tree.txt`에 전체 40자리가 적혀 있습니다 [leader, 2026-12-19, #1263]. 이 파일은 `scripts/renderer-tree.sh`가 쓰고, CI의 "Generated files are current"가 최신인지 검사합니다. 해시만으로 이름을 지으면 스키마를 바꾸지 않는 렌더러 수정(#1261)이 같은 이름 아래에서 사라지기 때문입니다. 고정한 리비전은 자기 `renderer/` 트리로 빌드한 렌더러를 정확히 받아야 하고(재현성), 다른 트리의 렌더러를 조용히 받아서는 안 됩니다. 내용과 체크섬 형식은 5.3.1의 버전 아티팩트와 같고, `schema-hash.txt`가 들어 있습니다. 모든 렌더러 아티팩트가 `schema-hash.txt`를 싣는 것은 이미 사실입니다.
3. **게시 위치: 고정 이름 릴리스 하나(소유자 결정).** GitHub 릴리스 `renderer-dev` 하나에 자산을 (스키마 해시, 렌더러 트리) 이름으로 쌓습니다. 주소는 `https://github.com/DarkPyonix/compose-rust/releases/download/renderer-dev/compose-rust-renderer-schema-{hash}-{tree}-{target}.tar.gz`입니다. 해시마다 태그나 릴리스를 만들지 않습니다. 이 릴리스는 프리릴리스로 표시하며 **crates.io에 올리지 않고 `main`에 닿지 않습니다.** 버전 태그 `v*`와 이름이 겹치지 않아 릴리스 절차(AGENTS.md의 Releasing)를 건드리지 않습니다.
4. **게시 자동화와 릴리스의 존재.** GitHub 릴리스는 태그가 있어야 하므로 `renderer-dev` 태그 하나가 있습니다. 이 태그는 소유자가 한 번 만들었고(2026-10-25) 옮기거나 지우지 않습니다. 워크플로는 태그도 릴리스도 만들지 않습니다. 소유자가 이 릴리스를 만들기 전에는 올리기 단계가 알림을 남기고 건너뛰며 실패하지 않습니다. `schema-hash.txt`나 `renderer-tree.txt`를 바꾸는 변경을 `develop`에 합치면 리더가 곧바로 이 워크플로를 실행합니다 [leader, 2026-11-21; 트리는 2026-12-19]. 개발 CI는 리더의 실행으로만 돈다는 AGENTS.md의 규칙 때문에 push 트리거는 두지 않으며, 이 단계는 워크플로 머리 주석의 병합 체크리스트에 적혀 있습니다(`nfr16_publish_runs_only_when_dispatched`). 실행되면 렌더러를 빌드해 `gh release upload renderer-dev --clobber`로 자산을 올리거나 바꿉니다. 올릴 때 정리도 합니다. 가장 최근 (해시, 트리) 20개, 릴리스된 버전 태그(`v*`) 각각의 (해시, 트리), 그리고 지금 `develop`의 (해시, 트리)는 남기고 나머지 자산을 지웁니다. 해시만으로 이름을 짓던 때의 자산(`compose-rust-renderer-schema-{hash}-{target}.tar.gz`와 `{hash}.source`)은 트리를 아는 리비전이 찾지 않으므로 모두 지웁니다. 릴리스 태그의 자산은 건드리지 않습니다 [leader, 2026-12-19]. 렌더러를 바꿀 때마다 새 이름이 생기므로, 오래된 리비전을 고정한 소비자의 자산은 해시만으로 이름을 짓던 때보다 빨리 20개 밖으로 밀립니다. 이것은 재현성의 대가로 받아들인 비용이며 [leader, 2026-12-19], 그런 소비자는 고정을 올리거나 `COMPOSE_RUST_RENDERER_DIR`로 직접 빌드한 렌더러를 씁니다. 릴리스된 버전과 `develop`이 고정한 최신 렌더러는 지워지지 않습니다. 자산을 지우는 것은 `renderer-dev` 릴리스에서만 허용되며, 스크립트는 다른 릴리스 이름을 받으면 GitHub를 부르기 전에 거절합니다 [leader, 2026-11-21](`nfr16_prune_only_on_renderer_dev`). 태그와 다른 릴리스는 만들지도 고치지도 지우지도 않습니다(`nfr16_no_tag_or_release_is_ever_changed`). 파일은 `.github/workflows/publish-schema-renderer.yml`, 이름은 "Publish schema renderer"이며 무거운 워크플로이므로 `KNOWN_HEAVY`에 넣습니다. 같은 (해시, 트리)의 자산이 이미 다 있으면 다시 만들지 않습니다. 해시가 같아도 트리가 다르면 새 이름으로 올립니다. 이 태그는 "태그는 `main`의 병합 커밋에만 붙인다"는 규칙의 유일한 예외이며, AGENTS.md의 Releasing에 그 예외가 적혀 있습니다.
5. **빌드 스크립트의 탐색.** 5.3.2의 순서를 따릅니다. 1(`COMPOSE_RUST_RENDERER_DIR`)과 2(워크스페이스 결과물)는 그대로입니다. 3의 캐시는 `.../renderer/schema-{hash}-{tree}/{target}`입니다. 트리가 다른 리비전은 같은 스키마의 캐시를 쓰지 않습니다. 4의 다운로드는 먼저 버전 릴리스를 받고, 받은 아티팩트의 `schema-hash.txt`가 크레이트의 해시와 같고 `renderer-tree.txt`가 크레이트의 트리와 같으면 그것을 씁니다. 트리를 말하지 않는 아티팩트(트리를 싣기 전의 릴리스)는 같은 트리로 보지 않습니다. 릴리스 뒤 렌더러만 바뀐 git 리비전이 바로 그런 아티팩트를 받으면 안 되는 경우이기 때문입니다 [leader, 2026-12-19]. 캐시도 두 파일이 모두 맞는 항목만 씁니다. 해시만으로 키를 짓던 캐시 항목(`schema-{hash}/{target}`)은 build script가 만나면 지웁니다 [leader, 2026-12-19]. 다르면 스키마 렌더러(`{hash}-{tree}` 이름)를 시도합니다. 둘 다 맞지 않으면 5.3.6의 불일치 실패입니다. 버전 릴리스가 맞는 흔한 경우에는 요청이 늘지 않습니다.
6. **`COMPOSE_RUST_RENDERER_URL`(선택).** 설정하면 `https://github.com/DarkPyonix/compose-rust/releases`를 대신하는 기준 주소로 쓰며, 그 아래에서 `download/v{version}/...`과 스키마 렌더러를 같은 규칙으로 찾습니다. 미러와 오프라인 CI를 위한 것이고 설치에 필요하지 않습니다. NFR-10은 그대로이며 설정하지 않은 빌드가 기본입니다.
7. **승격: develop CI가 빌드하고 릴리스는 승격합니다.** [user] "그래 그렇게 해" (2026-10-26), "develop CI가 렌더러를 빌드하고 릴리스가 그것을 승격한다"는 안에 대한 승인입니다. develop CI는 (스키마 해시, 렌더러 트리)마다 렌더러 자산을 `renderer-dev` 프리릴리스에 `--clobber`로 올립니다. 정리 규칙은 4와 같습니다. 릴리스가 없으면 건너뜁니다. 파일 이름의 해시는 `0x` 없는 소문자 16진수입니다. `v*` 태그 릴리스 워크플로는 태그 커밋의 렌더러를 `renderer-dev`에서 찾아 sha256을 검증하고, 빌드하지 않고 `v0.0.x` 릴리스로 승격합니다. 없으면 지금처럼 빌드합니다. 목적은 릴리스를 약 1.5시간에서 몇 분으로 줄이는 것입니다(v0.0.3의 Windows 정적 빌드 하나가 51분이었습니다).
8. **버전 파일보다 스키마 해시.** [leader, 2026-11-21] 렌더러의 `schema-hash.txt`가 크레이트의 해시와 같으면 `renderer.version`이 크레이트 버전과 달라도 받아들입니다. 맞아야 하는 것은 스키마이고, 캐시는 같은 스키마의 모든 버전이 함께 쓰며, 스키마 이름으로 게시된 렌더러는 다른 버전으로 승격될 수 있기 때문입니다. 크레이트가 자기 해시를 모르면 버전 검사는 그대로입니다. 테스트는 `nfr16_a_renderer_of_this_schema_is_not_refused_for_its_version`입니다.
9. **버전 릴리스의 404.** [leader, 2026-11-21] 버전 릴리스에 아티팩트가 없다는 404는 실패가 아니라 스키마 렌더러로 넘어가는 이유입니다. 버전을 올린 뒤 아직 릴리스되지 않은 리비전을 git으로 의존하는 경우가 이것입니다. 스키마 렌더러도 없으면 5.3.6의 불일치 실패이고, 메시지는 두 주소와 각각 게시되지 않았음을 말합니다. 테스트는 `nfr16_a_version_release_that_is_not_published_falls_through_to_the_schema_renderer`입니다.
10. **출처 파일과 승격 조건.** [leader, 2026-11-21] 게시된 묶음마다 `compose-rust-renderer-schema-{hash}-{tree}.source`가 함께 올라가며, 빌드한 커밋과 그 커밋의 `renderer/` 트리를 적습니다. 승격은 이 트리가 태그의 `renderer/` 트리와 같을 때만 합니다. 이름에 트리가 들어가므로 태그의 (해시, 트리) 이름을 찾는 것이 곧 이 조건이며, `.source`의 트리는 이름과 내용이 같은지 다시 확인하는 데 씁니다 [leader, 2026-12-19]. 해시만으로 이름을 짓던 때는 같은 해시의 자산을 다시 만들지 않아, 해시 아래의 렌더러가 태그보다 오래된 렌더러 코드일 수 있었습니다. 트리가 다르면 릴리스는 빌드합니다(`nfr16_promote_without_build`).
11. **iOS도 게시합니다.** [leader, 2026-11-21] 7의 자산 다섯 개 중 다섯 번째는 iOS XCFramework입니다. 데스크톱 네 타깃과 함께 `compose-rust-renderer-schema-{hash}-ios.tar.gz`로 올리며, 릴리스와 같은 스크립트로 묶습니다(`nfr16_ios_package_names_the_release_asset`).

**검토한 대안.**

| 안 | 내용 | 결과 |
|---|---|---|
| A. 해시마다 프리릴리스와 태그 `renderer-schema-{hash}` | 인증 없이 받고 해시별로 지우기 쉽습니다 | **기각.** CI가 `main` 병합 커밋이 아닌 커밋에 태그를 계속 만들게 되어 "태그는 `main`의 병합 커밋에만"이라는 규칙과 부딪힙니다 |
| B. CI 워크플로 아티팩트 | 태그가 없습니다 | 택하지 않음. 보존 기간이 지나면 사라지고, 내려받으려면 토큰이 필요해 설치에 설정이 필요 없다는 NFR-10과 맞지 않습니다 |
| C. 별도 호스트 또는 렌더러 전용 미러 저장소 | 이 저장소의 태그 규칙과 무관합니다 | 택하지 않음. 저장소나 호스트가 하나 늘고 쓰기 권한과 비용을 따로 관리해야 합니다. 나중에 필요하면 `COMPOSE_RUST_RENDERER_URL`의 기본값을 바꾸는 것으로 옮길 수 있습니다 |

**완료된 준비.** 소유자가 `renderer-dev` 프리릴리스와 태그를 만들었습니다(`develop` addb8307, 2026-10-25). Latest 릴리스는 버전 릴리스 그대로입니다.

**수용 기준 (테스트 이름).**

1. nfr16_schema_artifact_name_from_hash: 해시 `0x62b9a55ed371acad`, 트리 `0123456789ab…`와 타깃에서 `compose-rust-renderer-schema-62b9a55ed371acad-0123456789ab-macos-aarch64.tar.gz`가 나옵니다. 접두사 유무와 대소문자가 다른 입력도 같은 이름이 됩니다.
2. nfr16_fallback_order: 버전 릴리스의 해시가 맞으면 스키마 렌더러를 요청하지 않습니다. 다르면 요청합니다. `COMPOSE_RUST_RENDERER_DIR`이 설정돼 있으면 어느 쪽도 요청하지 않습니다.
3. nfr16_cache_key_is_schema_hash_and_renderer_tree: 같은 버전에 해시가 다른 두 빌드, 그리고 해시는 같고 렌더러 트리가 다른 두 빌드가 각각 서로 다른 캐시 디렉터리를 쓰고, 하나가 다른 하나를 캐시 적중으로 읽지 않습니다.
4. nfr16_mismatch_message_names_both_hashes_and_urls: 어느 아티팩트도 맞지 않을 때 메시지에 크레이트의 해시, 각 렌더러의 해시, 시도한 두 주소가 모두 나옵니다.
5. nfr16_renderer_url_override: `COMPOSE_RUST_RENDERER_URL`이 두 주소의 기준을 바꿉니다. 설정하지 않으면 기본 기준 주소를 씁니다.
6. nfr16_prune_keeps_recent_and_released: (해시, 트리) 25개와 릴리스 태그 둘이 있을 때 정리는 가장 최근 20개, 두 태그의 (해시, 트리), 지금 `develop`의 (해시, 트리)를 남기고 나머지를 지웁니다. 겹치면 한 번만 셉니다.
7. nfr16_publish_skips_without_release: `renderer-dev` 릴리스가 없으면 올리기 단계는 알림을 내고 0으로 끝나며 아무것도 만들지 않습니다.
8. nfr16_hash_spelling: 파일 이름에는 `0x` 없는 소문자 16진수가, 로그와 오류 메시지에는 `0x` 붙은 해시가 나옵니다.
9. nfr16_no_env_var_needed: 위 변수가 하나도 없는 환경에서 NFR-10의 수용 기준 1에서 6이 그대로 통과합니다.
10. nfr16_promote_without_build: `renderer-dev`에 태그 커밋의 (해시, 트리) 자산이 있고 sha256이 맞으면 릴리스 워크플로가 빌드 없이 `v0.0.x` 릴리스로 올립니다. sha256이 다르거나 자산이 없으면 빌드로 돌아갑니다.
11. nfr16_a_renderer_change_publishes_a_new_name: 스키마 해시는 같고 `renderer/` 트리만 다른 커밋에서 게시 계획은 publish=true를 내고, 같은 (해시, 트리)의 자산이 다 있으면 publish=false를 냅니다.
12. nfr16_renderer_tree_file_is_current: `compose-rust/renderer-tree.txt`가 `renderer/`의 git 트리 해시와 다르면 "Generated files are current"가 실패합니다.

**상태: Agreed (2026-10-26; 트리 키는 2026-12-19, #1263).** 승격(7)과 기준 10의 코드는 아직 없습니다.

### 5.4 워크트리 빌드 격리 (NFR-12)

**요구사항: 한 체크아웃에서 실행한 빌드는 다른 체크아웃의 파일을 읽지도 쓰지도 않습니다.**

Cargo는 path 패키지의 유닛 해시에 패키지 경로를 넣지 않습니다. 그래서 워크트리 여럿이 빌드 디렉터리 하나를 같이 쓰면, 내용이 같은 두 워크트리가 캐시 항목 하나가 되고, 컴파일 시점에 박히는 절대 경로(`env!("CARGO_MANIFEST_DIR")`, `include_str!`, 빌드 스크립트의 `OUT_DIR` 산출물, 5.3.4의 절대 이름)가 전부 먼저 빌드한 쪽 것이 됩니다. 결정과 확인된 사고 두 건은 INTENT D16에 있습니다.

#### 5.4.1 설정

1. **빌드 디렉터리는 Cargo의 기본값입니다.** 워크스페이스 루트 아래의 `target/`이고, 워크트리마다 따로입니다.
2. **`target-dir`을 적은 기계 로컬 설정을 두지 않습니다.** `.cargo/config.toml`에도, `CARGO_TARGET_DIR`에도 두지 않습니다. 절대 경로를 적어 두는 설정은 체크아웃을 옮기거나 워크트리를 만들 때마다 어긋날 자리를 하나 남깁니다.
3. **예외는 스스로 만들고 스스로 지우는 임시 디렉터리뿐입니다.** `scripts/tests/consumer-crate.test.sh`가 임시 디렉터리를 `CARGO_TARGET_DIR`로 쓰는 것이 그 경우입니다. 바깥 cargo와 같은 `target/`을 쓰면 잠금에서 멈추기 때문입니다.
4. `scripts/setup-worktrees.sh`가 이 상태를 만들고 확인하며, 워크트리별 빌드 디렉터리 크기와 남은 공간을 함께 보고합니다. 디스크가 D16이 받아들인 비용이므로, 349GB 사건이 사후가 아니라 사전에 보여야 합니다.

#### 5.4.2 소스 트리에 쓰는 도구

설정은 어긋날 수 있으므로 소스 트리에 쓰는 도구는 스스로 확인합니다.

- 자기가 컴파일된 크레이트 디렉터리(`env!("CARGO_MANIFEST_DIR")`)와 cargo가 실행 시점에 환경으로 알려 준 크레이트 디렉터리(`CARGO_MANIFEST_DIR`)를 비교합니다.
- 두 값이 같으면 그 디렉터리에 씁니다.
- 실행 시점 값이 없으면(cargo를 거치지 않고 바이너리를 직접 실행한 경우) 컴파일된 디렉터리를 씁니다. 의도한 트리를 알 방법이 달리 없고, 그것이 그 바이너리가 아는 유일한 트리입니다.
- 두 값이 다르면 **아무것도 쓰지 않고** 두 경로와 고치는 법을 찍으며 실패합니다.

#### 5.4.3 수용 기준

1. 6줄짜리 크레이트를 두 디렉터리에 같은 내용으로 두고 각자 빌드 디렉터리를 주면, 각 디렉터리의 `cargo run`이 자기 디렉터리를 출력합니다. **같은 빌드 디렉터리를 주면 두 번째가 첫 번째에서 컴파일된 바이너리를 실행한다는 것은 단언하지 않고 함께 보고만 합니다.** cargo가 나중에 이것을 고치더라도 검사가 빨개지면 안 되고, 고쳐지든 아니든 이 저장소가 빌드 디렉터리를 나눈다는 규칙은 그대로이기 때문입니다.
2. `CARGO_MANIFEST_DIR`을 빈 임시 디렉터리로 두고 codegen 바이너리를 실행하면 종료 코드가 0이 아니고, 그 디렉터리는 비어 있으며, 메시지에 두 경로가 모두 나옵니다.
3. 이 저장소의 어떤 워크트리에도 `target-dir` 설정이 없고, 환경에 `CARGO_TARGET_DIR`도 없습니다.
4. `scripts/setup-worktrees.sh`와 에이전트 런처(`scripts/launch-agent.sh`)가 같은 규칙을 따릅니다. 런처는 빌드 디렉터리를 스스로 적지 않고 `scripts/setup-worktrees.sh`에 맡깁니다.

1과 3과 4를 `scripts/tests/worktree-target.test.sh`가, 2를 `dioxus-compose/tests/codegen_tree.rs`가 확인합니다. `scripts/setup-check.sh`도 이 체크아웃 하나에 대해 3을 봅니다.

**2026-09-22 측정.** 자기 `target/`에 처음부터 빌드하는 데(`cargo build --workspace --tests`, 레지스트리 캐시는 더운 상태) 23초가 걸렸고 `target/`은 1.0GB가 됐습니다. `scripts/check.sh`를 한 번 돌리면 벤치마크까지 포함해 2.0GB가 됩니다. 워크트리 여덟 개가 같이 쓰던 빌드 디렉터리 하나는 그때 16GB였습니다. 워크트리마다 나누는 쪽이 이 기계에서는 디스크도 덜 씁니다. 공유 디렉터리는 워크트리 여덟 개분의 핑거프린트를 한꺼번에 들고 있으면서 아무도 치우지 않기 때문입니다.

### 5.5 AWT 없는 데스크톱 렌더러 (NFR-14)

> **현황(2026-10-17).** macOS와 Linux에서 develop이 배포하는 데스크톱 렌더러는 Kotlin/Native 정적 렌더러이고 AWT를 쓰지 않습니다. 기본값 전환은 PR #113(3be2ec74, 2026-10-04 병합)으로 들어왔고 이슈 #22는 닫혔습니다. Windows는 아직 GraalVM native-image AWT 경로입니다. 그 경로는 Windows 렌더러(§5.6, PR #119, #174)가 들어오기 전까지만 남고, compose-rust가 내는 길은 Kotlin/Native뿐입니다(소유자, 2026-10-17).

**2026-10-03 소유자 결정(INTENT D4).** 배포되는 데스크톱 렌더러는 AWT를 쓰지 않습니다. 렌더러가 자기 창을 직접 열고 Compose 장면을 그 창에 붙여 그립니다. macOS와 Linux는 Kotlin/Native 정적 라이브러리이고, Windows는 Kotlin/Native `mingwX64`로 같은 길을 갑니다(§5.6, NFR-13). GraalVM native-image 위의 AWT 경로는 Windows 렌더러가 NFR-13을 통과할 때까지 Windows가 지금 내는 것으로만 남습니다.

| 플랫폼 | 창 | 렌더러 | 입력기 경로 |
|---|---|---|---|
| macOS | AppKit `NSWindow`를 렌더러가 직접 엶 | Kotlin/Native 정적 라이브러리 | `NSTextInputClient`에서 Compose의 플랫폼 텍스트 입력으로 |
| Linux | X11 창을 렌더러가 직접 엶 | Kotlin/Native 정적 라이브러리 | XIM, ibus, fcitx에서 Compose의 플랫폼 텍스트 입력으로 |
| Windows | Win32 창을 렌더러가 직접 엶 | Kotlin/Native `mingwX64` 정적 라이브러리(NFR-13) | IMM32/TSF에서 Compose의 플랫폼 텍스트 입력으로 |

창 코드의 자리는 Compose의 포크입니다(INTENT D19, FR-19.8).

수용 기준:

1. 아무 설정 없이 빌드한 데스크톱 샘플이 macOS와 Linux에서 Kotlin/Native 렌더러를 링크합니다. 링크된 실행 파일에 AWT와 JVM이 없습니다(`libawt`, `libjvm`, `JNI_OnLoad_*` 심볼이 없고, 실행 중 `java.home`을 찾지 않음). 빌드 산출물을 검사하는 테스트로 확인합니다. Windows는 NFR-13의 기준이 같은 것을 확인합니다.
2. 앱을 빌드하는 기계에 JDK도 GraalVM도 필요 없습니다. 렌더러는 D10대로 아티팩트로 옵니다.
3. 스모크 호스트가 세 플랫폼에서 창을 띄워 그리고, 창을 닫으면 `run`이 0을 돌려줍니다(CI).
4. FR-19의 수용 기준(19.4, 19.7)이 이 경로에서 통과합니다.
5. §6 IME 체크리스트 아홉 항목이 세 플랫폼의 이 빌드에서 통과합니다(사람이 확인). Compose의 플랫폼 텍스트 입력을 우회하는 경로가 코드에 없습니다.
6. §7 접근성: 접근성 트리가 노출되고, macOS VoiceOver, Windows Narrator, Linux Orca(AT-SPI)가 Text와 Button 라벨을 읽습니다(사람이 확인).
7. §5.1 프레임 예산과 NFR-3 무게 기준을 이 빌드에서 잽니다.
8. **시작 시간(macOS).** 프로세스를 켠 때부터 렌더러가 `first frame drawn`을 찍을 때까지입니다. 출시마다 실제 Mac에서 판정하고, 숫자를 기계, macOS 버전, 날짜와 함께 이 항목에 적습니다. CI는 시간을 출력만 하고 판정하지 않습니다. CI의 가상 기계는 같은 창에 0.28초에서 2.2초까지 걸려, 사용자의 Mac을 대신하지 못합니다 (`[leader 승인] (darkpyonix leader, 2026-12-27, #1250)`).
   - **처음 켤 때**: 그 Mac이 한 번도 켜 보지 않은 앱을 켠 시간의 중앙값이 1.5초 이하입니다.
   - **다시 켤 때**: 같은 앱을 그 뒤에 켠 시간의 중앙값이 300 ms 이하입니다.
   - **재는 방법**: `scripts/bench/macos-start.py <앱.app>`. 앱을 새 이름으로 다섯 벌 복사하고 서명해, 벌마다 처음 한 번과 그 뒤 세 번을 켭니다. 같은 크기의 아무 일도 하지 않는 프로그램도 처음 켜 보고, macOS가 새 프로그램을 확인하는 데 드는 몫을 함께 적습니다.
   - **2026-12-27**, Mac mini(Apple M1, 16GB), macOS 26.5.1, `owner-checks` 샘플(2026-12-26 빌드, 44MB, 960x700 창), 다른 작업이 도는 중(부하 7~8): 처음 켤 때 1042~1555 ms, 중앙값 1044 ms(5번). 다시 켤 때 157~225 ms, 중앙값 174 ms(15번). 두 기준 모두 충족입니다. 아무 일도 하지 않는 같은 크기의 프로그램도 처음에는 682~693 ms가 듭니다.
   - 재지 않은 것: Mac을 다시 시동한 직후, 인터넷에서 받아 공증된 앱, Windows와 Linux.
   - CI에서는 새 창이 화면 시계를 기다리지 않고 첫 프레임을 그리는지만 판정합니다(`nfr14_a_new_window_draws_its_first_frame_without_waiting_for_its_display_clock`).

### 5.6 Windows 단일 실행 파일 (NFR-13)

> **현황(2026-10-26).** Kotlin/Native `mingwX64` 렌더러는 PR #119(`feature/windows-kotlin-native`)와 그 위의 PR #174로 2026-10-24에 develop에 병합됐습니다(이슈 #24는 열려 있음).

**2026-10-03 소유자 결정(INTENT D18). 실험이 아니라 정식 통합입니다.** Windows 렌더러는 Kotlin/Native(`mingwX64`)로 빌드한 정적 라이브러리(`renderer/windows/`, `staticlib-windows/`)이고, Rust 앱의 MSVC 실행 파일에 링크됩니다. Skia와 skiko의 C++ 부분은 MSVC로 빌드해 같은 실행 파일에 들어갑니다. Compose와 skiko의 `mingwX64` 타깃은 Compose 포크의 커밋입니다(INTENT D19). 경계와 그 이유는 INTENT D18에 있습니다.

**2026-10-26 소유자 결정: Windows 배포는 Kotlin/Native 정적 렌더러뿐입니다.** compose-rust가 Windows에 내는 렌더러는 `mingwX64` 정적 라이브러리(MSVC로 링크) 하나이고, Windows 앱은 macOS처럼 실행 파일 하나입니다. DLL, `icudtl.dat`, `include`가 없습니다. 자산 이름 `compose-rust-renderer-v<ver>-windows-x64.tar.gz`는 그대로 두고, 다음 버전부터 macOS, Linux와 같은 정적 키트를 뜻합니다. 대상은 Windows 10 이상이며 `D3DCOMPILER_47`을 불러오는 것은 허용합니다. GraalVM은 compose-rust의 배포에서 빠집니다. GraalVM 단일 바이너리는 확장 플러그인 포크(`thisisthepy/compose-multiplatform-extended`, 그쪽 #48 게이트)의 몫입니다. 실제 하드웨어 확인은 소유자의 Windows PC에서 하고, CI는 WARP를 씁니다. [user] "아니지 compose-rust는 kn만 사용하는거잖아" (2026-10-17), "그리고 Graal도 애초에 단일 바이너리로 나와야 하는데 그게 아니던데? dll, dat 그대로 있잖아. 분명 하나로 합치는걸 하자고 한지가 언젠데." (2026-10-26). `win32_window.c`는 그대로 둡니다(소유자의 C 하나 결정, 2026-10-04). 옮기는 일은 #26입니다.

**MinGW는 렌더러 아티팩트를 만드는 빌드 안에만 있습니다.** 앱을 빌드하는 사람의 툴체인은 Rust의 기본 Windows 타깃(`x86_64-pc-windows-msvc`)과 MSVC 링커이고, MinGW 툴체인, MinGW DLL, `windows-gnu` 타깃 어느 것도 요구하지 않습니다. 렌더러 아티팩트에 들어가는 MinGW 오브젝트는 MSVC 링커가 뜻을 바꾸지 않고 읽도록 고쳐진 것입니다(생성자 섹션, 되감기 정보).

수용 기준:

1. 샘플을 빌드한 결과물이 실행 파일 하나이고, 불러오는 DLL이 Windows 시스템 DLL뿐입니다. 빌드 산출물의 import 표를 검사하는 테스트로 확인합니다.
2. `icudtl.dat` 없이 글자가 그려집니다.
3. 함수 여러 개를 지나는 Kotlin 예외가 잡히고, 잡히지 않은 예외는 보고된 뒤 종료됩니다(테스트).
4. MinGW 오브젝트를 고치는 단계를 빼면 2와 3이 실패하는 것을 대조 테스트가 확인합니다.
5. 스모크 호스트가 창을 띄우고 0으로 끝납니다(Windows CI).
6. §6 IME 체크리스트 핵심 5개를 통과합니다(Windows에서 손으로 확인).
7. 접근성 트리가 노출됩니다(NFR-8과 같은 기준, Windows).
8. 앱을 빌드하는 기계에 MinGW 툴체인이 없어도 `cargo build`가 성공하고, 앱의 Rust 타깃은 `x86_64-pc-windows-msvc`입니다.

### 5.7 데스크톱 애플리케이션은 실행 파일 하나 (NFR-15)

**2026-10-03 소유자 결정(INTENT D17). compose-rust 1.0.0(2026-11-14)의 요구사항입니다.** compose-rust로 만든 데스크톱 애플리케이션은 macOS, Windows, Linux 모두에서 실행 파일 하나입니다.

이것은 INTENT D2와 D4에서 따라 나옵니다. 애플리케이션은 `cargo build`가 내는 Rust 실행 파일이고(D2), AWT 없는 렌더러는 Kotlin/Native 정적 라이브러리라 그 실행 파일에 링크됩니다(D4, Windows는 D18). Skia와 skiko의 C++ 부분, ICU 데이터도 같은 실행 파일 안에 들어갑니다.

| 플랫폼 | 실행 파일 안에 있는 것 | 실행 파일이 불러오는 것 |
|---|---|---|
| macOS | 앱, compose-rust, 렌더러, Compose, Skia, skiko C++ | 시스템 프레임워크와 `/usr/lib`의 시스템 라이브러리 |
| Windows | 위와 같고 ICU 데이터 포함(§5.6) | Windows 시스템 DLL |
| Linux | 위와 같고 ICU 데이터 포함 | 배포판의 시스템 라이브러리(libc, X11, GL, fontconfig, FreeType 계열) |

수용 기준:

1. 세 플랫폼에서 샘플을 릴리스로 빌드한 결과물이 실행 파일 하나입니다. 그 실행 파일을 빈 디렉터리에 홀로 복사해 실행하면 창이 뜨고 샘플을 그립니다.
2. 실행 파일이 불러오는 라이브러리가 위 표의 시스템 라이브러리뿐입니다. macOS는 `otool -L`, Linux는 `DT_NEEDED`, Windows는 import 표를 검사하는 테스트로 확인합니다. 렌더러, Skia(`libskiko-*`, `skiko-windows-*.dll`), JVM, AWT 라이브러리 이름이 나오면 실패입니다.
3. `icudtl.dat`이 실행 파일 옆에도 시스템 경로에도 없는 상태에서 한국어 단어 경계와 글자 그리기가 맞습니다.
4. 실행 중 렌더러가 경로로 라이브러리를 찾는 일이 없습니다(`dlopen`, `LoadLibrary`, `System.load`로 우리 라이브러리를 여는 코드가 없음).
5. 앱을 빌드하는 기계에 필요한 것은 Rust 툴체인과 그 플랫폼의 기본 링커뿐이고, 렌더러 아티팩트는 D10대로 빌드 스크립트가 받아 옵니다. 앱의 `Cargo.toml`에 compose-rust 한 줄 외에 빌드 설정(`.cargo/config.toml`, `RUSTFLAGS` 포함)을 요구하지 않습니다. Windows의 C 런타임은 2026-10-03 소유자 결정("(b)안으로 가자")대로 크레이트의 빌드 스크립트가 정적 C 런타임을 링크하고 부딪히는 기본 라이브러리를 막아서 맞춥니다(INTENT D18).
   - `.cargo/config.toml`도 `RUSTFLAGS`도 없는 새 앱이 windows-latest에서 빌드됩니다.
   - 그 실행 파일의 `dumpbin /dependents` 결과에 Windows 시스템 DLL만 나오고 `vcruntime140.dll`, `msvcp140.dll`이 없습니다.
   - 그 실행 파일이 빈 폴더에서 실행되어 창을 띄웁니다.
   - 동적 C 런타임으로 미리 빌드된 C/C++ 라이브러리와 섞여 링커가 `RuntimeLibrary` 불일치(LNK2038)를 내면, 빌드 스크립트가 어느 라이브러리가 동적 런타임인지와 무엇을 하면 되는지를 짚는 메시지를 냅니다. 테스트로 확인합니다.
   - 같은 샘플을 동적 런타임과 정적 런타임으로 각각 링크한 실행 파일 크기를 재서 여기에 적습니다. [Windows x64 CI 실행 42116487399](https://github.com/DarkPyonix/compose-rust/actions/runs/42116487399/job/127563694530)의 디버그 `consumer.exe`: 기본값(정적 vcruntime·C++ 런타임, 시스템 UCRT) 80,384,000바이트, `DXC_WINDOWS_CRT=dynamic` 80,345,088바이트, `+crt-static`(UCRT 포함) 80,731,136바이트입니다. 기본값은 동적 링크보다 38,912바이트 큽니다.
6. FR-22.6의 번들(FR-22.6 표의 앱, 패키지, 스토어 패키지 형식)은 이 실행 파일 하나와 아이콘, 메타데이터만 담습니다.

### 5.8 메모리 안정성 (NFR-17)

2026-10-26에 소유자가 Mac에 띄워 둔 샘플 앱들(sample-v0.0.3, 채팅, 메모장, 상점, 통계의 Kotlin/Native와 GraalVM 빌드)이 이틀 뒤 모두 4기가를 넘었다고 보고했습니다. 같은 Mac에서 채팅 샘플의 입력창에 글자를 치고 메시지를 보내면 한 메시지에 약 17MB씩 `MALLOC_SMALL`이 늘고, 입력을 멈추면 늘지 않습니다. 그래픽 쪽(IOSurface, IOAccelerator, graphics)은 늘지 않습니다. 늘어난 것은 Rust 쪽 힙이고, 런타임이 노드를 갱신할 때마다 속성 버퍼 하나(약 1.5KB)를 풀에 쌓아 두고 다시 꺼내 쓰지 않는 것이 원인입니다. 런타임은 모든 플랫폼이 공유하므로 이 증상은 플랫폼에 묶이지 않습니다.

**요구사항.** 화면이 프레임마다 바뀌어도 런타임이 보유한 메모리는 프레임 수에 비례해 늘지 않습니다. 풀과 스크래치 버퍼는 크기에 상한이 있습니다.

**수용 기준.**

1. 노드 80개짜리 화면에서 상태를 매 프레임 바꾸며 5000 프레임을 그릴 때, 200프레임 이후의 살아 있는 힙 증가가 256KB 미만입니다. `compose-rust/tests/compose_memory.rs`의 `nfr_17_live_memory_does_not_grow_with_the_frames_drawn`이고, 수정 전에는 500MB를 넘습니다.
2. macOS CI에서 샘플 앱 하나에 합성 입력으로 수천 프레임을 그린 뒤 physical footprint가 시작 값의 두 배 미만입니다. 수치를 이 항목에 기록합니다. 미완료.
3. 같은 검사를 Windows와 Linux 렌더러에서도 돌립니다. 미완료.

## 6. IME 수용 체크리스트 (FR-5, M1)

native-image 빌드에서 macOS와 Windows 각각 수동으로 확인합니다.

**2026-10-03(INTENT D4, NFR-14): 확인 대상은 배포되는 빌드, 즉 AWT 없는 렌더러입니다.** 아래의 macOS 결과는 그 전의 native-image(AWT) 빌드에서 얻은 것이므로, macOS, Linux, Windows의 AWT 없는 빌드에서 아홉 항목을 다시 확인합니다.

**macOS arm64 결과 (2026-09-21, Liberica NIK 25, native-image 빌드)**: 5개 항목을 사람이 직접 확인했습니다. 조합 과정 표시, 조합 중 자모 단위 백스페이스, 조합 중 화살표 이동 시 확정 후 이동, 문장 중간 삽입, 한글 폰트 폴백입니다. **M1의 관문이 이 항목이었고, 통과했습니다.**

확인 절차: `COMPOSE_RUST_SMOKE_IME=1 desktop/scripts/smoke-test.sh`로 텍스트 필드가 있는 스모크 창을 띄우고 한국어 입력기로 입력합니다. 이 플래그가 없으면 창에 라벨과 버튼만 있어서 타이핑할 곳이 없습니다.

남은 4개는 미확인이며, 자동화할 수 없으므로 사람이 실행해야 합니다.

여기서 발견한 실패 양상을 남겨 둡니다. 등록되지 않은 입력 경로는 빌드도 렌더링도 멀쩡히 통과한 뒤, 입력기가 텍스트 필드를 건드리는 순간 Objective-C 예외로 프로세스를 abort시킵니다. Java 스택 트레이스 없이 창이 그냥 사라지므로, 이 증상이 보이면 실행 로그에서 `JNI Lookup Exception`과 그 앞의 `NoSuchMethodError`를 먼저 찾으십시오. 근본 대응은 `ImeReachabilityFeature`가 패키지 단위로 등록하는 것입니다(INTENT D9-macOS).

- [x] "안녕하세요" 입력 시 조합 과정이 정상 표시됨
- [x] 조합 중 백스페이스로 자모 단위 삭제
- [x] 조합 중 화살표로 커서 이동 시 조합 확정 후 이동
- [x] 문장 중간에 커서를 두고 한글 삽입
- [ ] 멀티라인 필드에서 조합 중 Enter 처리 (조합 확정과 줄바꿈/제출 구분)
- [ ] 한글이 섞인 긴 텍스트 붙여넣기
- [ ] 일본어/중국어 IME 후보창이 커서 위치에 뜸
- [ ] Host가 `TextChanged`를 받는 동안 조합이 리셋되지 않음
- [x] 한글 폰트 폴백 (두부 문자 없음)

native-image(AWT) 빌드에서 실패하면 INTENT D4의 이전 결정에 따라 native-image 설정(ServiceLoader, JNI/리플렉션 config, 로케일/문자셋)부터 점검합니다. AWT 없는 빌드에서는 그 플랫폼의 창이 입력기 사건을 Compose의 플랫폼 텍스트 입력에 넘기는 자리부터 봅니다.

**입력 경로 등록은 반드시 빌드 시점 Feature(`ImeReachabilityFeature`)로 합니다.** 메타데이터에 `allDeclaredMethods`를 쓰면 안 됩니다. JDK가 선언만 하고 라이브러리에 넣지 않은 네이티브 메서드(`CInputMethod.nativeHandleEvent`)까지 링크 대상이 되어, Java 스택 트레이스 없이 dyld 단계에서 라이브러리 로드가 실패합니다. 반대로 등록이 부족하면 렌더링까지 정상 동작한 뒤 입력기가 텍스트 필드를 건드리는 순간 프로세스가 abort합니다.

## 7. 접근성 (NFR-8)

**2026-09-21: 네이티브 이미지가 라벨된 접근성 트리를 노출하고, 트리를 읽어도 죽지 않습니다.**

| | JVM 개발 셸 | native-image (수정 전) | native-image (수정 후) |
|---|---|---|---|
| 트리 요소 수 | 14 | 1 | 12 |
| 라벨된 컨트롤 | 있음 | 없음 | `AXStaticText`, `AXButton` |
| 질의 후 프로세스 | 정상 | 중단(exit 134) | 정상 |

### 원인: 네이티브 링크에서 클래스가 제거됨

Objective-C 쪽은 Java의 역할(role)을 **클래스 이름 문자열**로 바꿔 `NSClassFromString`으로 찾습니다. 그래서 `GroupAccessibility`, `ButtonAccessibility`, `StaticTextAccessibility`, `IgnoreAccessibility`를 심볼로 참조하는 코드가 이미지 안에 없습니다. `-force_load`가 오브젝트를 가져와도 링커가 참조 없는 클래스로 보고 제거합니다. 수정 전 빌드에는 아카이브의 `*Accessibility` 클래스 38개 중 12개만 남아 있었고, 사라진 것이 정확히 역할이 가리키는 클래스들이었습니다.

`NSClassFromString`이 nil을 반환하고, `[nil alloc]`이 nil이 되고, 그 nil을 AppKit이 자식 배열에 넣으려다 예외를 던집니다.

**정적 분석이 이것을 볼 수 없습니다.** 문제가 Java 도달 가능성이 아니라 네이티브 링크에 있기 때문입니다. `--exact-reachability-metadata`가 아무 누락도 보고하지 않으면서 증상이 그대로였던 이유입니다.

기각된 가설 둘을 기록해 둡니다. `GetFieldID(AccessibleRole, "key")` 실패는 원인이 아닙니다. 해당 네이티브가 **호출조차 되지 않았습니다**. Java 예외도 아닙니다. Java 예외는 `NSGenericException`으로 나타나며 실제 예외는 `NSInvalidArgumentException`이었고, 이는 nil 자식만이 만듭니다.

### 수정

`build-native.sh`가 아카이브에서 `*Accessibility` 클래스 목록을 읽어 전부 링크 루트(`-Wl,-u`)로 지정합니다. JDK가 역할을 추가해도 목록이 낡지 않습니다. 이미지 크기는 50KB 늘었습니다.

`desktop/scripts/tests/accessibility-link.test.sh`가 아카이브의 클래스와 빌드된 라이브러리의 클래스를 비교해 누락이 있으면 실패합니다. 빌드도 스모크 테스트도 둘 다 통과하므로, 이 검사가 없으면 부재를 알 방법이 없습니다. CI의 macOS 빌드 뒤에 붙였습니다.

### 7.2 Kotlin/Native 데스크톱 렌더러 접근성 (#418, #419)

2026-10-03부터 배포되는 데스크톱 렌더러는 AWT 없는 Kotlin/Native 정적 라이브러리입니다(NFR-14). 각 플랫폼 창은 Compose semantics 트리를 플랫폼 접근성 트리로 내보내고, 화면 판독기와 자동화 도구가 요청하는 동작을 Compose semantics 동작과 Host 사건으로 연결해야 합니다.

- **macOS (`NSAccessibility`, #418)**:
  - 단일 창(`runRenderer`)과 다중 창(`MacosWindowBackend`) 모두 런루프 턴(`pumpHost`)을 돌아 포인터·키보드·접근성 사건을 Compose 장면으로 전달하고, semantics가 바뀔 때마다 `NSAccessibility` 트리(`AppKitAccessibilityTree`, `backdrop.accessibilityChildren`)의 바뀐 요소를 갱신합니다(§7.3, [leader, 2026-12-01]: 기술적 정정이며 판독기는 여전히 모든 변경을 봅니다).
  - `Button`과 클릭 가능한 컨테이너(`Row`, `Column`, `Box`, `Surface`, `Card`에 `OnClick`이 붙은 노드, FR-46)가 모두 `AXButton` 역할과 자식 텍스트를 합친 라벨로 노출됩니다.
  - 외부 프로세스(`System Events` / `AXUIElement`)나 프로세스 안 스냅샷(`accessibilitySnapshot`)이 창을 처음 질의할 때부터 트리가 채워져 있어야 하며, `AXPress`(`accessibilityPerformPress`), 값 설정(`setAccessibilityValue`), 포커스 이동(`setAccessibilityFocused`)을 호출하면 `HostEvent`가 전달되고 새 프레임과 갱신된 접근성 트리가 그려집니다.
  - 요소의 `AXPosition`/`AXFrame`은 그려진 자리와 같은 화면 좌표입니다. 창의 접근성 트리는 위가 원점인 장면 좌표를 창 내용의 화면 사각형 위쪽에서부터 재서 놓습니다(호스트 뷰가 뒤집힌 뷰든 아니든 같음). 주 디스플레이의 위나 아래에 있는 디스플레이의 창도, 1x와 2x에서도 같습니다(#937, 포크 #257, 핀 c7fc0146은 #1085). 시험: 포크 `extended/window/native/macos/test/AccessibilityFrameTest.kt`의 `a_control_at_the_top_of_the_content_ends_at_the_contents_top_edge`, `a_control_at_the_bottom_of_the_content_starts_at_the_contents_bottom_edge`, `a_window_on_a_display_above_or_below_the_primary_one_keeps_its_controls_in_place`, `the_button_in_the_issue_reads_where_it_is_drawn`, `an_unflipped_host_view_still_counts_the_scenes_y_down_from_the_top`, `the_windows_reader_frames_are_where_its_view_draws_them`. 두 번째 디스플레이와 VoiceOver 커서는 사람이 확인합니다(darkpyonix#141).
- **Linux (`AT-SPI2`)**: 세션 버스에 `org.a11y.atspi.Accessible`, `Component`, `Action`, `Value`, `Text`, `EditableText` 인터페이스로 역할, 라벨, 상태, 동작을 노출합니다.
- **Windows (`UI Automation`, #419)**: `WM_GETOBJECT` / `IRawElementProviderSimple`에서 역할과 이름뿐 아니라 컨트롤 패턴(`IInvokeProvider`, `IValueProvider`, `IToggleProvider`, `IRangeValueProvider`), 상태, 포커스, 계층(`IRawElementProviderFragment`), 동작 라우팅을 노출해야 합니다(미완료, #419).
- **iOS (`UIAccessibility`) / Android (`AccessibilityNodeProvider`)**: 각 플랫폼의 Compose UI 기본 접근성 브리지가 semantics 트리를 그대로 노출합니다.

### 수용 기준

- [x] native-image의 접근성 트리가 JVM과 같은 구조로 노출됨
- [x] 트리를 질의해도 프로세스가 중단되지 않음
- [x] Kotlin/Native macOS 렌더러(단일 창·다중 창)가 `NSAccessibility` 트리에 `AXButton`, `AXStaticText`, `AXTextField`, `AXCheckBox` 역할과 라벨·값·상태를 노출하고, `AXPress`(`accessibilityPerformPress`)와 포인터 클릭으로 `HostEvent.Clicked`가 전달되어 화면과 접근성 트리가 바뀌는 자동 테스트(`renderer/macos/test/MacosAccessibilityTest.kt`)가 통과함 (#418)
- [ ] macOS VoiceOver가 Text와 Button 라벨을 읽음: **사람이 확인해야 합니다**
- [ ] Tab 키 포커스 순회
- [ ] Windows UI Automation 컨트롤 패턴·상태·계층·동작 노출 및 Narrator 확인 (#419)

VoiceOver 수동 절차는 `experiments/accessibility/README.md`에 있습니다. 오늘까지는 VoiceOver를 켜는 것만으로 프로세스가 죽어서 2단계를 넘어갈 수 없었고, 이제 끝까지 진행할 수 있습니다.

### 7.3 접근성 갱신은 바뀐 것만 (NFR-8, NFR-9, `Agreed`)

[leader, 2026-12-01]에 합의되었다(#1148).

**측정된 문제.** 2026-12-01 macOS 릴리스 빌드 xctrace 프로필에서 접근성 트리를 매 프레임 처음부터 다시 만들었습니다. `ComposeWindow.describeForReaders` → `describeTree` → `describe(SemanticsNode)`가 프레임마다 UI 스레드 1.01ms를 썼고(120Hz 예산 8.33ms의 12%), 같은 화면의 순수 Compose는 0입니다. 그린 프레임마다 트리 전체를 다시 서술하고(`pushIfChanged(afterDrawing = true)`) 그 목록을 앞 목록과 통째로 비교하기 때문입니다. 비교가 같으면 OS에는 아무것도 가지 않지만 서술과 비교 비용은 매 프레임 남습니다. macOS Kotlin/Native에서는 렌더러가 시작할 때 `listenForReader()`로 "판독기가 듣는 중"을 영구히 켜고, 단일 창 경로가 한 프레임에 서술을 세 번까지 부릅니다.

**규칙.**

1. **변경의 출처는 Compose입니다.** 창은 `PlatformContext.SemanticsOwnerListener`의 신호(`onSemanticsOwnerAppended`, `onSemanticsOwnerRemoved`, `onSemanticsChange`, `onLayoutChange`)만 변경으로 봅니다. 변경 신호는 무효화된 semantics 노드 id를 알려 줍니다(포크 작업). "프레임을 그렸다"는 변경이 아닙니다. 신호가 없는 프레임에서는 트리를 걷지 않고, 서술하지 않고, 비교하지 않고, OS를 부르지 않습니다.
2. **보내는 단위는 노드입니다.** OS에 가는 것은 신호가 알려 준 노드 가운데 semantics가 실제로 바뀐 노드, 새로 생긴 노드, 사라진 노드뿐입니다. 플랫폼 요소는 semantics 노드 id로 유지되고, 바뀌지 않은 노드의 플랫폼 요소는 같은 객체로 남으며 알림도 없습니다. 구조 알림(`NSAccessibilityLayoutChangedNotification`, UIA `StructureChanged`, AT-SPI `children-changed`)은 바뀐 부모에만 보냅니다.
3. **자리는 물을 때 계산합니다.** 판독기가 요소의 사각형을 물으면(`accessibilityFrame`, UIA `get_BoundingRectangle`, AT-SPI `GetExtents`) 그 노드의 `boundsInWindow`로 계산합니다. 그래서 레이아웃만 바뀌는 애니메이션(폭 전환, 스크롤, 이동)은 OS에 아무것도 보내지 않고, 포커스된 요소가 움직였을 때만 위치 변경 알림 하나를 보냅니다. 이 규칙은 판독기의 질의가 장면과 같은 스레드에 도착한다는 것이 플랫폼마다 시험으로 증명된 곳에만 적용됩니다. **증명되지 않거나 다른 스레드로 오는 플랫폼에서는 바뀐 노드의 사각형을 변경과 함께 보냅니다(대체 경로).** 이때도 사각형이 바뀐 노드만 보내고, 레이아웃 신호가 없는 프레임에는 보내지 않습니다.
4. **판독기가 없으면 아무것도 하지 않습니다.** 플랫폼이 보조 기술이 듣고 있다고 말하지 않는 동안(macOS `voiceOverEnabled` 또는 창이 질의를 받음, Windows `UiaClientsAreListening`, Linux `org.a11y.Status`) 리스너는 무효화된 노드 id만 상한 있는 집합에 모으고 서술하지 않습니다. 판독기의 첫 질의에서 전체를 한 번 서술합니다. 렌더러는 시작할 때 듣는 상태를 강제로 켜지 않습니다(`listenForReader()`를 시작 시 부르지 않음).
5. **한 프레임에 서술은 많아야 한 번입니다.** 같은 프레임의 두 번째 호출은 상수 시간에 끝납니다. `onFrameDrawn`에 서술을 거는 일은 없습니다.
6. **비용 상한.**
   - 변경 신호가 없는 프레임: 접근성 경로의 비용은 상수(플래그 하나 읽기)이고 할당 0회입니다.
   - 변경이 있는 프레임: 서술은 바뀐 노드 수에 비례합니다.
   - 수치 상한은 측정에서 정합니다. #1148의 화면(dioxus-compose `experiments/nfr9-width-transition`, macOS 릴리스 빌드, Kotlin/Native)에서 판독기가 듣는 상태로 (가) semantics가 바뀌지 않는 폭 전환과 (나) 1000개 노드 중 하나의 라벨이 프레임마다 바뀌는 경우를 xctrace(Time Profiler)로 재고, 접근성 함수(`describeForReaders` 이하)의 프레임당 UI 스레드 시간 p99를 같은 화면의 순수 Compose 기준선과 함께 이 항목 아래에 기기, OS, 빌드 설정과 같이 적습니다. 원자료는 dioxus-compose `experiments/nfr9-width-transition/results/profile/`에 둡니다. 첫 상한은 (나)의 측정값에 50% 여유를 더한 값이고, 그 값이 정해질 때 측정값과 함께 이 문장에 적습니다. 실행이 안정되면 상한을 좁힙니다([leader, 2026-12-01]). 그 전까지 (가)의 기준은 측정 하한 안에서 0입니다.
7. **소유.** Kotlin/Native 창(macOS, Windows, Linux)과 `AccessibilityCache`, `SceneSemantics`, `ComposeWindow.describeForReaders`, 플랫폼별 트리(`AppKitAccessibilityTree`, `AtspiWindow`, `win32_window.c`의 UIA 제공자), 노드 id를 알려 주는 변경 신호는 포크(`thisisthepy/compose-multiplatform-core-extended`, `extended`)에서 고칩니다. 이 저장소의 것은 GraalVM 경로(`renderer/desktop/src/AppKitAccessibility.kt`의 `NativeSemantics`와 `AppKitWindow.kt`, `Win32Window.kt`, `X11Window.kt`의 호출)와 Kotlin/Native 렌더러의 창 연결(`renderer/macos/src/MacosRenderer.kt`, `MacosWindowBackend.kt`, `renderer/windows/src/Win32Window.kt`, `renderer/linux/src/LinuxWindow.kt`)입니다. iOS, Android, Web은 Compose 기본 접근성 브리지를 쓰고, 같은 규칙을 지키는지 시험으로 확인합니다.
8. **노드마다 시험 태그를 달지 않습니다.** 배포되는 렌더러는 Host 노드마다 `testTag`를 붙이지 않습니다. 태그가 붙으면 모든 노드가 semantics 노드가 되어 접근성 트리와 그 서술 비용이 노드 수만큼 자라기 때문입니다. 시험 실행만 시작할 때 한 번 읽는 설정(`DXC_NODE_TEST_TAGS=1` 또는 같은 이름의 JVM 속성)으로 켭니다. iOS는 `testTag`를 `accessibilityIdentifier`로 내보내므로, 그 식별자가 필요한 앱도 이 설정으로 켭니다. NFR-9 시험(§5.1)과 §7.3의 접근성 시험은 이 설정을 끈 채 돌아 배포되는 렌더러를 잽니다([leader, 2026-12-01]).

### 수용 기준

1. 판독기가 듣는 동안, semantics를 바꾸지 않는 연속 애니메이션(투명도, `graphicsLayer` 이동, 폭 전환)이 도는 창에서 첫 프레임 뒤 OS로 가는 접근성 갱신이 0건이고 트리 서술이 0회입니다. 시험: `nfr9_accessibility_animation_without_semantics_change_sends_nothing`(macOS, Windows, Linux 각각), 포크 `extended/window/scene/test/AccessibilityUpdateTest.kt`의 `an_animation_that_changes_no_semantics_describes_nothing_after_the_first_frame`.
2. 노드 1000개 화면에서 노드 하나의 라벨이 바뀌면 OS로 가는 갱신은 그 노드 하나이고 나머지 999개의 플랫폼 요소는 같은 객체로 남습니다. 시험: `nfr9_accessibility_one_node_change_updates_that_node_only`(플랫폼마다), 포크 `a_changed_label_updates_that_element_only`.
3. 변경 신호가 무효화된 노드 id를 알려 줍니다. 시험: 포크 `a_semantics_change_reports_the_invalidated_node_ids`.
4. 노드 하나가 생기거나 사라지면 구조 알림은 그 부모에만 갑니다. 시험: `nfr9_accessibility_added_node_notifies_its_parent_only`.
5. 판독기의 질의가 장면 스레드에 도착합니다. 플랫폼마다 시험 하나: `nfr9_accessibility_macos_reader_query_arrives_on_the_scene_thread`, `nfr9_accessibility_windows_reader_query_arrives_on_the_scene_thread`, `nfr9_accessibility_linux_reader_query_arrives_on_the_scene_thread`. 통과하지 않는 플랫폼은 규칙 3의 대체 경로를 쓰고, 그 플랫폼에서 `nfr9_accessibility_fallback_pushes_bounds_of_changed_nodes_only`가 통과합니다.
6. 레이아웃만 바뀌는 애니메이션 중에 판독기가 묻는 사각형이 그 프레임에 그려진 자리와 같습니다(§7.2의 `AXFrame` 시험과 같은 기준). 시험: `nfr9_accessibility_bounds_are_read_when_asked_during_a_resize_animation`.
7. 판독기가 듣지 않는 동안 서술이 0회이고, 판독기의 첫 질의에 전체 트리가 있습니다. 시험: `nfr9_accessibility_no_reader_describes_nothing`, `nfr9_accessibility_first_reader_query_sees_the_whole_tree`.
8. **이 저장소 몫, 포크 핀과 무관하게 지금 고칩니다.** macOS Kotlin/Native 렌더러가 시작할 때 `listenForReader()`로 듣는 상태를 고정하지 않고(`MacosRenderer.kt`, `MacosWindowBackend.kt`), `onFrameDrawn`에 `describeForReaders`를 걸지 않아 그린 프레임 하나에 서술이 많아야 한 번입니다. 시험: `renderer/macos/test/`의 `nfr9_accessibility_startup_does_not_latch_reader_listening`, `nfr9_accessibility_describes_at_most_once_per_frame`(단일 창과 다중 창).
9. 비용: 규칙 6의 방법으로 잰 (가)가 측정 하한 안에서 0이고, (나)가 측정값으로 정한 상한 안입니다. 수치를 이 항목에 적습니다. 시험: `nfr9_accessibility_cost_stays_inside_the_frame_budget`.
10. Android, Web, iOS: 1과 2를 Compose 기본 브리지 위에서 확인합니다([leader, 2026-12-01]). Android는 에뮬레이터에 시험용 `AccessibilityService`를 설치하고 adb로 켜서(`enabled_accessibility_services`, `accessibility_enabled 1`), 바뀌지 않는 장면 동안 그 서비스가 받은 `AccessibilityEvent`를 셉니다. 서비스가 앱 창을 보았는지와, 라벨을 한 번 바꾸면 사건이 오는지를 함께 확인해 살아 있는 서비스로 판정합니다: `nfr9_accessibility_android_animation_sends_nothing`. Web은 접근성 DOM 덧층의 변화를 셉니다: `nfr9_accessibility_web_animation_sends_nothing`. iOS는 우리가 셀 수 있는 지점이 없으므로 지금은 VoiceOver로 **사람이 확인합니다**. 그 절차는 소유자 확인 목록(darkpyonix#141)에 있습니다. TalkBack과 브라우저 판독기로 읽히는지도 사람이 확인합니다.

## 8. 열린 질문 추적

[PROJECT.md](../PROJECT.md#열린-질문)의 열린 질문 표를 참고하세요. 결정이 나면 해당 SPEC 항목을 `Agreed`로 올리고 INTENT에 결정을 기록합니다.

### FR-52 앱 글꼴: 글꼴 스택과 테마 기본 글꼴 (`Agreed`, 이슈 #304)

근거: 리더 판단, 소유자 위임 2026-10-26, 기록 #299.

요청한 쪽: Ember. 번들한 Inter와 Pretendard가 macOS, Windows, Linux의 모든 화면에서 쓰여야 한다. 지금은 역할마다 글꼴 파일 하나만 이름 붙일 수 있고, 그 글꼴에 없는 글자(Inter의 한글)는 기계의 글꼴(Apple SD Gothic Neo, 맑은 고딕)에서 온다. Skia는 등록한 글꼴을 시스템 글꼴보다 뒤에 찾기 때문이다.

#### 52.1 규칙

1. **글꼴 스택은 `AssetKind::Font` 에셋이다.** 바이트는 `CRFS` 매직, 버전 1, 패밀리 수, 패밀리마다 얼굴 수와 얼굴 id(전부 little endian `u32`)다. 어떤 글꼴 형식도 `CRFS`로 시작하지 않으므로 새 에셋 종류도 스키마 해시 변경도 없다. 작성 API는 `FontStack::new().family([...]).register()`다.
2. 패밀리 하나는 한 서체의 얼굴들이고, 굵기와 기울임은 각 파일에서 읽는다. 텍스트는 첫 패밀리로 쓰고, 첫 패밀리에 글리프가 없는 글자는 그 글자를 가진 다음 패밀리로 쓴다. 어느 패밀리에도 없으면 플랫폼 대체 글꼴이다.
3. 등록하지 않은 얼굴 id를 담은 스택은 통째로 거절하고 `ProtocolError`를 보낸다.
4. **`Theme::with_default_font(id)`** 는 `Mono`를 뺀 모든 역할을 그 글꼴로 해석한다. 역할이 없는 텍스트가 글꼴 목록을 주지 않으면 테마의 `Body` 글꼴을 쓴다.
5. 글자 단위 대체는 `Text`, `Button`, `Chip`, 라벨을 그리는 모든 위젯, `TextField`에 같이 적용되고, 측정 호출과 그리기가 같은 값을 낸다. FR-48.1 규칙 3(글꼴 목록의 글자 단위 대체)도 같은 구현이다.
6. 역할이 없는 `TextField`는 `Text`처럼 `font` 목록을 받는다.
7. 같은 패밀리 이름의 두 얼굴은 두 얼굴로 남는다.

#### 52.2 수용 기준

1. 스택 바이트가 왕복하고 글꼴 파일과 섞이지 않는다(fr52_a_font_stack_round_trips_in_order, fr52_font_stack_bytes_are_never_a_font_file).
2. `with_default_font`가 `Mono`를 뺀 모든 역할을 채운다(fr52_a_default_font_names_every_role_but_mono).
3. 스택으로 쓴 `Text`, `Button`, `Chip`, `TextField`의 한글이 번들한 한글 얼굴로 그려진다(fr52_text_in_a_stack_takes_hangul_from_the_shipped_korean_face 등). 한글 얼굴이 없으면 그렇지 않다(fr52_without_the_korean_face_hangul_comes_from_the_machine).
4. 글꼴 목록의 다음 글꼴로 넘어간 글자의 측정값이 그린 값과 같다(fr48_missing_glyph_falls_to_next_font).
5. 데스크톱 렌더러 셋(macOS, Linux, Windows Kotlin/Native와 GraalVM)은 같은 인터프리터 파일로 빌드되므로 위 테스트가 그 셋을 덮는다. 실제 창에서 본 확인은 Ember 화면으로 따로 한다.
