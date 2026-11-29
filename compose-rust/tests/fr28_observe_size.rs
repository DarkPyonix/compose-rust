//! A node's size report, and the opt-in that also reports a resize inside one class.

mod support;

use compose_rust::protocol::{BatchEncoder, Mutation, decode_batch};
use compose_rust::ui::*;
use compose_rust::{ComposeHost, Modifier as WireModifier};
use support::Tree;

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

fn record(modifier: WireModifier) -> Vec<u8> {
    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::SetModifier {
            node_id: 1,
            index: 3,
            modifier,
        })
        .unwrap();
    encoder.finish().unwrap()[12..].to_vec()
}

/// With the flag off, the record is the one a size report always was: tag 16, the token in
/// the first word and a second word of zero. A Renderer that predates the flag reads it as
/// it always did.
#[test]
fn fr28_every_dp_off_by_default_keeps_the_record_bytes() {
    let bytes = record(WireModifier::ObserveSize {
        token: 9,
        every_dp: false,
    });
    let mut expected = Vec::new();
    expected.extend_from_slice(&3_u16.to_le_bytes());
    expected.extend_from_slice(&28_u16.to_le_bytes());
    expected.extend_from_slice(&1_u32.to_le_bytes());
    expected.extend_from_slice(&3_u16.to_le_bytes());
    expected.extend_from_slice(&16_u16.to_le_bytes());
    expected.extend_from_slice(&9_u64.to_le_bytes());
    expected.extend_from_slice(&0_u64.to_le_bytes());
    assert_eq!(bytes, expected);

    let on = record(WireModifier::ObserveSize {
        token: 9,
        every_dp: true,
    });
    assert_eq!(on[..20], expected[..20], "only the second word differs");
    assert_eq!(on[20..], 1_u64.to_le_bytes());
}

/// Both values decode back to themselves, and a second word that is neither 0 nor 1 is a
/// record the two sides disagree about.
#[test]
fn fr28_every_dp_round_trips_and_refuses_a_bad_flag() {
    for every_dp in [false, true] {
        let mutation = Mutation::SetModifier {
            node_id: 1,
            index: 3,
            modifier: WireModifier::ObserveSize { token: 9, every_dp },
        };
        let mut encoder = BatchEncoder::default();
        encoder.encode(&mutation).unwrap();
        let bytes = encoder.finish().unwrap().to_vec();
        assert_eq!(decode_batch(&bytes), Ok(vec![mutation]));
    }
    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::SetModifier {
            node_id: 1,
            index: 3,
            modifier: WireModifier::ObserveSize {
                token: 9,
                every_dp: true,
            },
        })
        .unwrap();
    let mut bytes = encoder.finish().unwrap().to_vec();
    let last = bytes.len() - 8;
    bytes[last] = 2;
    assert!(decode_batch(&bytes).is_err());
}

/// The builder: `observe_size` sends the flag off, `observe_size_every_dp` sends it on.
#[test]
fn fr28_the_builder_sends_every_dp_only_when_asked() {
    let (_host, tree) = start(|| {
        Column!(modifier = Modifier.observe_size(9), {});
    });
    let dump = tree.dump();
    assert!(
        dump.contains("ObserveSize { token: 9, every_dp: false }"),
        "{dump}"
    );

    let (_host, tree) = start(|| {
        Column!(modifier = Modifier.observe_size_every_dp(9), {});
    });
    let dump = tree.dump();
    assert!(
        dump.contains("ObserveSize { token: 9, every_dp: true }"),
        "{dump}"
    );
    assert_eq!(dump.matches("ObserveSize").count(), 1, "{dump}");
}

mod observed_nodes {
    use std::cell::{Cell, RefCell};

    use compose_rust::protocol::{HostEvent, Mutation, ProtocolError, decode_batch};
    use compose_rust::runtime::{
        Composable, MutableState, mutable_state_of, remember, remember_node_size,
    };
    use compose_rust::ui::*;
    use compose_rust::{Batch, Host, Modifier as WireModifier, Recomposer, Runtime};

    thread_local! {
        static SEEN: RefCell<Vec<(u32, u32)>> = const { RefCell::new(Vec::new()) };
        static TOKEN: Cell<i64> = const { Cell::new(0) };
        static STAYING: Cell<i64> = const { Cell::new(0) };
        static SHOWN: RefCell<Option<MutableState<bool>>> = const { RefCell::new(None) };
    }

    /// A runtime that wraps the composition the way one that writes trees of its own
    /// under a composable's node does, and keeps what `observed_nodes` said after each call.
    struct Wrapper(Recomposer);

    impl Wrapper {
        fn record(&self) {
            SEEN.with_borrow_mut(|seen| *seen = self.0.observed_nodes());
        }
    }

    impl Runtime for Wrapper {
        fn batch(&self) -> &Batch {
            self.0.batch()
        }

        fn batch_mut(&mut self) -> &mut Batch {
            self.0.batch_mut()
        }

        fn rebuild(&mut self) {
            Runtime::rebuild(&mut self.0);
            self.record();
        }

        fn render(&mut self, frame_time_nanos: Option<u64>) {
            Runtime::render(&mut self.0, frame_time_nanos);
            self.record();
        }

        fn handle_event(&mut self, event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
            self.0.handle_event(event)
        }
    }

    #[Composable]
    fn screen() {
        let shown = remember(|| mutable_state_of(true));
        SHOWN.with_borrow_mut(|slot| *slot = Some(shown));
        if shown.get() {
            let size = remember_node_size();
            TOKEN.set(size.token());
            Box!(modifier = Modifier.observe_size(size.token()));
        }
        let staying = remember_node_size();
        STAYING.set(staying.token());
        Box!(modifier = Modifier.observe_size(staying.token()));
    }

    /// A runtime that wraps the composition finds the node a composable's size token is on,
    /// and stops finding it once the composable leaves.
    #[test]
    fn fr28_observed_nodes_name_the_node_a_token_is_on() {
        let mut host = Host::new(|| {
            std::boxed::Box::new(Wrapper(Recomposer::new(screen))) as std::boxed::Box<dyn Runtime>
        });
        let first = decode_batch(host.rebuild().unwrap()).unwrap();
        let measured: Vec<(u32, u32)> = first
            .iter()
            .filter_map(|mutation| match mutation {
                Mutation::SetModifier {
                    node_id,
                    modifier: WireModifier::ObserveSize { token, .. },
                    ..
                } => Some((*node_id, *token as u32)),
                _ => None,
            })
            .collect();
        let token = TOKEN.get() as u32;
        let staying = STAYING.get() as u32;
        let node = measured
            .iter()
            .find_map(|&(node, t)| (t == token).then_some(node))
            .expect("the first box asked to be measured");
        let other = measured
            .iter()
            .find_map(|&(node, t)| (t == staying).then_some(node))
            .expect("the second box asked to be measured");
        let mut expected = vec![(node, token), (other, staying)];
        expected.sort_unstable();
        assert_eq!(
            SEEN.with_borrow(Clone::clone),
            expected,
            "every measured node, in node id order",
        );

        SHOWN.with_borrow(|shown| shown.as_ref().unwrap().set(false));
        let _ = host.render_frame(0).unwrap();
        assert_eq!(
            SEEN.with_borrow(Clone::clone),
            vec![(other, staying)],
            "a node that left the composition is still reported",
        );
    }
}
