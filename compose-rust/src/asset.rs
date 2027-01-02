//! Pictures: registering the bytes once and drawing them by id.
//!
//! An asset is not part of the tree. It is bytes that have to reach the Renderer before
//! anything can draw them and have to outlive the frame that does, which is the opposite
//! of a node: a node is re-sent whenever it changes and points at nothing after the call
//! that carried it.
//!
//! So an asset is registered and forgotten, the way a message is posted and forgotten. It
//! rides out on the batch the current call produces, and everything after that is the id.

use crate::schema::AssetKind;
use std::borrow::Cow;
use std::cell::{Cell, RefCell};
use std::marker::PhantomData;
use std::sync::Arc;

/// The bytes of one registration: compiled into the program, or handed over at run time.
///
/// Bytes handed over at run time belong to the registry, which drops them when the asset is
/// released. A font a page loads and lets go of is a megabyte, and keeping every one for the
/// life of the process is a leak however rarely it happens. `Arc` rather than `Rc` because a
/// thread's registrations move to the thread the UI runs on.
#[derive(Clone)]
pub(crate) enum AssetBytes {
    Static(&'static [u8]),
    Owned(Arc<[u8]>),
}

impl AssetBytes {
    fn is(&self, bytes: &'static [u8]) -> bool {
        match self {
            AssetBytes::Static(known) => std::ptr::eq(*known, bytes),
            AssetBytes::Owned(_) => false,
        }
    }
}

impl std::ops::Deref for AssetBytes {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        match self {
            AssetBytes::Static(bytes) => bytes,
            AssetBytes::Owned(bytes) => bytes,
        }
    }
}

/// Where bytes of the program itself are, for a Renderer that reads them in place.
///
/// Only [`StaticBytes::new`] makes one, and it takes `'static` bytes. A Renderer that reads
/// at this address after the call that carried it, or after the asset was released, still
/// reads the program's own bytes. Bytes the application built or read at run time go away
/// when they are released, and the compiler refuses them here:
///
/// ```compile_fail,E0597
/// let font: Vec<u8> = vec![0, 1, 0, 0];
/// let bytes = compose_rust::asset::StaticBytes::new(&font);
/// ```
///
/// ```
/// static FONT: &[u8] = b"\x00\x01\x00\x00";
/// let bytes = compose_rust::asset::StaticBytes::new(FONT);
/// assert_eq!(bytes.len(), 4);
/// ```
///
/// It is a number and a length, and nothing in this crate reads through it. One decoded from
/// a batch says what the batch said, which need not be true, so an encoder refuses to send it
/// ([`ProtocolError::DecodedAddress`](crate::protocol::ProtocolError::DecodedAddress)).
/// The two compare equal when they name the same bytes.
///
/// The bytes have to stay for as long as the process does. A library that is unloaded while
/// the application runs takes its `static` bytes with it, so it must not register a font.
#[derive(Clone, Copy, Debug)]
pub struct StaticBytes {
    address: u64,
    len: u32,
    /// Whether an encoder may send it: false for one that was read out of a batch.
    sendable: bool,
}

impl PartialEq for StaticBytes {
    fn eq(&self, other: &Self) -> bool {
        (self.address, self.len) == (other.address, other.len)
    }
}

impl Eq for StaticBytes {}

impl StaticBytes {
    /// Where `bytes` are. A file of 4 GiB or more, which no record can name, is given the
    /// length 0, and the Renderer reports it as a file it cannot read.
    pub fn new(bytes: &'static [u8]) -> Self {
        Self {
            address: bytes.as_ptr() as usize as u64,
            len: u32::try_from(bytes.len()).unwrap_or(0),
            sendable: true,
        }
    }

    /// What a record said, for the decoder.
    pub(crate) const fn decoded(address: u64, len: u32) -> Self {
        Self {
            address,
            len,
            sendable: false,
        }
    }

    /// A record of the protocol vectors, which names no memory: no address, or no length.
    pub(crate) const fn naming_nothing(address: u64, len: u32) -> Self {
        assert!(address == 0 || len == 0);
        Self {
            address,
            len,
            sendable: true,
        }
    }

    pub(crate) const fn sendable(&self) -> bool {
        self.sendable
    }

    pub fn address(&self) -> u64 {
        self.address
    }

    pub fn len(&self) -> u32 {
        self.len
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }
}

/// Whether the Renderer of this target reads a font in the program where it is. The Android,
/// iOS and web ones read a font into memory of their own whatever they are given, and the
/// web's Skia cannot see the Host's address at all.
const READS_FONTS_IN_PLACE: bool = cfg!(any(
    target_os = "macos",
    target_os = "linux",
    target_os = "windows"
));

impl AssetKind {
    /// The picture format the bytes' header names, or `None` where it names none this
    /// crate knows.
    ///
    /// Bytes fetched from the network often arrive with a `Content-Type` that is wrong or
    /// missing, and the Renderer refuses a WebP, GIF or AVIF registered under a kind its
    /// header disagrees with. Asking the bytes is how an application picks the kind:
    ///
    /// ```ignore
    /// if let Some(kind) = AssetKind::sniff(&bytes) {
    ///     let id = register_owned(kind, bytes);
    /// }
    /// ```
    ///
    /// Recognised: PNG, JPEG, WebP, GIF, AVIF (a still picture or a sequence) and SVG (an
    /// `<svg` element, after any byte order mark, XML declaration, comments and white
    /// space). Only the header is read, so a truncated or corrupt file can still be named
    /// here and be refused by the Renderer.
    pub fn sniff(bytes: &[u8]) -> Option<AssetKind> {
        if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
            return Some(AssetKind::Png);
        }
        if bytes.starts_with(&[0xFF, 0xD8, 0xFF]) {
            return Some(AssetKind::Jpeg);
        }
        if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
            return Some(AssetKind::Webp);
        }
        if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
            return Some(AssetKind::Gif);
        }
        if is_avif(bytes) {
            return Some(AssetKind::Avif);
        }
        if is_svg(bytes) {
            return Some(AssetKind::Svg);
        }
        None
    }
}

/// Whether the bytes open with an ISO base media `ftyp` box whose major or compatible
/// brands name AVIF: `avif` for a still picture, `avis` for a sequence.
fn is_avif(bytes: &[u8]) -> bool {
    if bytes.len() < 16 || &bytes[4..8] != b"ftyp" {
        return false;
    }
    let size = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) as usize;
    let end = size.min(bytes.len());
    if end < 16 {
        return false;
    }
    let brand = |at: usize| &bytes[at..at + 4] == b"avif" || &bytes[at..at + 4] == b"avis";
    // The major brand, then the compatible brands after the minor version.
    brand(8) || (16..end.saturating_sub(3)).step_by(4).any(brand)
}

/// Whether the bytes are an SVG document: its first element is `<svg`, once a byte order
/// mark, white space, an XML declaration, a doctype and comments are passed over.
fn is_svg(bytes: &[u8]) -> bool {
    let mut rest = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(bytes);
    loop {
        while let [first, tail @ ..] = rest {
            if first.is_ascii_whitespace() {
                rest = tail;
            } else {
                break;
            }
        }
        if rest.starts_with(b"<svg") {
            return true;
        }
        let close: &[u8] = if rest.starts_with(b"<?") {
            b"?>"
        } else if rest.starts_with(b"<!--") {
            b"-->"
        } else if rest.starts_with(b"<!") {
            b">"
        } else {
            return false;
        };
        match rest.windows(close.len()).position(|window| window == close) {
            Some(at) => rest = &rest[at + close.len()..],
            None => return false,
        }
    }
}

/// One registration, waiting for the batch that carries it.
pub(crate) struct PendingAsset {
    pub(crate) asset_id: u32,
    pub(crate) kind: AssetKind,
    pub(crate) bytes: AssetBytes,
}

impl PendingAsset {
    /// Where the font file is, when it is part of the program and this target's Renderer
    /// reads it there. `None` is an asset that is copied into the batch: bytes the registry
    /// owns, any other kind of asset, and a font list, which is not a font file.
    pub(crate) fn font_in_place(&self) -> Option<StaticBytes> {
        match self.bytes {
            AssetBytes::Static(bytes)
                if READS_FONTS_IN_PLACE
                    && self.kind == AssetKind::Font
                    && !bytes.starts_with(&crate::fonts::FONT_STACK_MAGIC) =>
            {
                Some(StaticBytes::new(bytes))
            }
            _ => None,
        }
    }
}

thread_local! {
    /// What has been registered, so the same picture asked for twice is one registration.
    ///
    /// The kind is kept beside the bytes because a new Renderer has to be told all of this
    /// again, and a registration is bytes, an id and what the bytes are.
    static REGISTERED: RefCell<Vec<(AssetBytes, u32, AssetKind)>> =
        const { RefCell::new(Vec::new()) };
    static QUEUE: RefCell<Vec<PendingAsset>> = const { RefCell::new(Vec::new()) };
    /// Ids the application let go of, waiting for the batch that tells the Renderer.
    static RELEASES: RefCell<Vec<u32>> = const { RefCell::new(Vec::new()) };
    /// Fonts set aside by [`lazy_asset`]: an id handed out, the bytes kept here until the
    /// Renderer asks for them. An entry stays after its bytes have been sent, so a font
    /// let go of and needed again goes out again under the same id.
    static LAZY: RefCell<Vec<(&'static [u8], u32, AssetKind)>> = const { RefCell::new(Vec::new()) };
    /// The last id handed out. Counted here and not read off the registry's length,
    /// because a released id leaves a hole and the next registration must not reuse it:
    /// a stale `Paint` would then silently name a different brush.
    static LAST_ID: Cell<u32> = const { Cell::new(0) };
    /// Whether the batch being made carries the fonts of `LAZY` too: see [`with_lazy_sent`].
    static LAZY_SENT: Cell<bool> = const { Cell::new(false) };
    /// The registrations that [`AssetHold`]s keep. One that nobody holds is not here.
    static HELD: RefCell<Vec<Held>> = const { RefCell::new(Vec::new()) };
}

/// What keeps one held registration.
struct Held {
    asset_id: u32,
    /// How many [`AssetHold`]s there are.
    holds: usize,
    /// [`asset`], [`register_owned`] or [`lazy_asset`] handed the id out as well, so it stays
    /// after the last hold, until it is released by name.
    standing: bool,
}

/// The id [`asset`] returns for a registered picture, and what an `Image` or an icon
/// names it by.
pub type AssetId = u32;

/// Registers one picture and returns the id an [`Image`](fn@crate::ui::Image) draws it by.
///
/// ```ignore
/// static HERO: &[u8] = include_bytes!("../assets/hero.svg");
///
/// rsx! { Image { asset_id: asset(AssetKind::Svg, HERO), height: 240.0 } }
/// ```
///
/// Call it wherever the picture is drawn, including in a component body that runs every
/// render. The second call with the same bytes returns the first call's id and queues
/// nothing, so a screen that draws the same picture every frame registers it once.
///
/// The bytes are `'static` because a registration is carried by whichever batch the
/// current call produces, which is not always the call this was made in, and because
/// `include_bytes!` is what an application almost always has.
pub fn asset(kind: AssetKind, bytes: &'static [u8]) -> u32 {
    if let Some(id) = REGISTERED.with_borrow(|registered| registered_id(registered, bytes)) {
        keep_until_released(id);
        return id;
    }
    register(kind, AssetBytes::Static(bytes))
}

/// The id was handed out by a call that nothing counts, so the last hold does not end it.
fn keep_until_released(asset_id: u32) {
    HELD.with_borrow_mut(|held| {
        if let Some(entry) = held.iter_mut().find(|entry| entry.asset_id == asset_id) {
            entry.standing = true;
        }
    });
}

/// One place's share in a registered picture, font or brush, made with [`hold`].
///
/// The bytes stay registered while any hold on them is left. A clone is one more share, and
/// dropping a share gives it back.
///
/// It belongs to the thread that made it, because registrations do. Make it on the UI
/// thread: where the application starts on another thread, what was held before the UI
/// started stays registered for as long as the UI runs.
#[derive(Debug, Eq, PartialEq)]
pub struct AssetHold {
    asset_id: AssetId,
    of_this_thread: PhantomData<*const ()>,
}

impl AssetHold {
    /// The id an [`Image`](fn@crate::ui::Image), an icon or a font list names the bytes by.
    /// It is good for as long as a hold is left.
    pub fn id(&self) -> AssetId {
        self.asset_id
    }
}

impl Clone for AssetHold {
    fn clone(&self) -> Self {
        HELD.with_borrow_mut(|held| {
            if let Some(entry) = held
                .iter_mut()
                .find(|entry| entry.asset_id == self.asset_id)
            {
                entry.holds += 1;
            }
        });
        Self {
            asset_id: self.asset_id,
            of_this_thread: PhantomData,
        }
    }
}

impl Drop for AssetHold {
    fn drop(&mut self) {
        // A hold kept in a thread's own storage can outlive the registry as the thread ends,
        // and there is nothing left to give back then.
        let last = HELD.try_with(|held| {
            let mut held = held.borrow_mut();
            let at = held
                .iter()
                .position(|entry| entry.asset_id == self.asset_id)?;
            held[at].holds -= 1;
            (held[at].holds == 0).then(|| held.swap_remove(at))
        });
        if let Ok(Some(Held {
            standing: false, ..
        })) = last
        {
            forget(self.asset_id);
        }
    }
}

/// Registers bytes for as long as the returned value, or a clone of it, is kept.
///
/// This is for a place that means to let go: a picture an agent sent, or one drawn in a
/// colour the user may change. Two places that hold the same bytes share one id, and the
/// Renderer drops its copy when the last of them lets go. In a component, keep the hold with
/// `remember_with_key`, so that leaving the screen drops it:
///
/// ```ignore
/// let picture = remember_with_key(svg.clone(), || hold(AssetKind::Svg, svg.into_bytes()));
/// Image!(picture.id());
/// ```
///
/// Bytes that [`asset`], [`register_owned`] or [`lazy_asset`] was given too, before or after,
/// stay until [`release_asset`] or [`release_owned`] is called for them, whatever becomes of the
/// holds. While a hold is left, that call ends only their own share, and the last hold sends the
/// release.
pub fn hold(kind: AssetKind, bytes: impl Into<Cow<'static, [u8]>>) -> AssetHold {
    let bytes = bytes.into();
    let known = REGISTERED.with_borrow(|registered| match &bytes {
        Cow::Borrowed(bytes) => registered_id(registered, bytes),
        Cow::Owned(bytes) => id_of_content(registered, bytes),
    });
    // `lazy_asset` handed an id out without registering anything yet, which counts the same.
    let standing = known.is_some()
        || LAZY.with_borrow(|lazy| lazy.iter().any(|(known, _, _)| **known == *bytes));
    let asset_id = known.unwrap_or_else(|| {
        register(
            kind,
            match bytes {
                Cow::Borrowed(bytes) => AssetBytes::Static(bytes),
                Cow::Owned(bytes) => AssetBytes::Owned(Arc::from(bytes)),
            },
        )
    });
    HELD.with_borrow_mut(
        |held| match held.iter_mut().find(|entry| entry.asset_id == asset_id) {
            Some(entry) => entry.holds += 1,
            None => held.push(Held {
                asset_id,
                holds: 1,
                standing,
            }),
        },
    );
    AssetHold {
        asset_id,
        of_this_thread: PhantomData,
    }
}

/// Registers bytes no registration holds yet, under the id `lazy_asset` gave them or a new one.
fn register(kind: AssetKind, bytes: AssetBytes) -> u32 {
    // Bytes set aside by `lazy_asset` already have their id, and font lists name them by
    // it, so registering them now sends them under that id rather than a new one.
    let set_aside = LAZY.with_borrow(|lazy| {
        lazy.iter()
            .find(|(known, _, _)| **known == *bytes)
            .map(|(_, id, _)| *id)
    });
    // Ids start at one. Zero is what a node with no asset property reads as, so handing it
    // out would make "no picture" and "the first picture" the same value on the wire.
    let asset_id = REGISTERED.with_borrow_mut(|registered| {
        let asset_id = set_aside.unwrap_or_else(|| {
            let asset_id = LAST_ID.get() + 1;
            LAST_ID.set(asset_id);
            asset_id
        });
        registered.push((bytes.clone(), asset_id, kind));
        asset_id
    });
    QUEUE.with_borrow_mut(|queue| {
        queue.push(PendingAsset {
            asset_id,
            kind,
            bytes,
        });
    });
    asset_id
}

/// Sets a font aside: returns the id [`asset`] would give the same bytes, and sends
/// nothing until the Renderer asks for it.
///
/// A Korean face is over a megabyte and an application's screens use a small part of it.
/// Named as `FontRef::LazyAsset(id)` in a font list, or as a family of a
/// [`FontStack::lazy_family`](crate::FontStack::lazy_family), the face is looked for only
/// where a letter is missing from every font before it. The Renderer then asks for the
/// bytes, and they go out on the batch that answers. Until they arrive, such a letter is
/// drawn in the next font of the list that has it, or in the machine's own.
///
/// ```ignore
/// static SUBSET: &[u8] = include_bytes!("../assets/fonts/Pretendard-KSX1001.otf");
/// static FULL: &[u8] = include_bytes!("../assets/fonts/Pretendard-Regular.otf");
///
/// let fonts = FontRefs::new([
///     FontRef::Asset(asset(AssetKind::Font, SUBSET)),
///     FontRef::LazyAsset(lazy_asset(AssetKind::Font, FULL)),
/// ]);
/// ```
///
/// Bytes already registered with [`asset`] give that registration's id, and the candidate
/// is a font the Renderer already holds. Calling [`asset`] with these bytes later sends
/// them under the id this returned. Like [`asset`], the same bytes give the same id every
/// time, so this can run in a component body.
pub fn lazy_asset(kind: AssetKind, bytes: &'static [u8]) -> u32 {
    if let Some(id) = REGISTERED.with_borrow(|registered| registered_id(registered, bytes)) {
        keep_until_released(id);
        return id;
    }
    if let Some(id) = LAZY.with_borrow(|lazy| {
        lazy.iter()
            .find(|(known, _, _)| std::ptr::eq(*known, bytes))
            .or_else(|| lazy.iter().find(|(known, _, _)| *known == bytes))
            .map(|(_, id, _)| *id)
    }) {
        return id;
    }
    let asset_id = LAST_ID.get() + 1;
    LAST_ID.set(asset_id);
    LAZY.with_borrow_mut(|lazy| lazy.push((bytes, asset_id, kind)));
    asset_id
}

/// An id for bytes that are registered, used and released inside one batch, such as the
/// body of a web answer too long for its record. Counted with every other id, so it never
/// names an asset the application holds, and never kept, so nothing is sent again after a
/// resync.
#[cfg(feature = "webview")]
pub(crate) fn transient_id() -> u32 {
    let asset_id = LAST_ID.get() + 1;
    LAST_ID.set(asset_id);
    asset_id
}

/// The Renderer needs the bytes of `asset_id`: queues its registration for the next batch.
///
/// Returns false for an id the Host has nothing for, which is the Renderer's mistake and
/// queues nothing. An id whose registration is already waiting for its batch queues
/// nothing more. An id the Host has sent before is sent again: the Renderer asks only for
/// what it does not hold, as after a release.
pub(crate) fn want(asset_id: u32) -> bool {
    let registered = REGISTERED.with_borrow(|registered| {
        registered
            .iter()
            .find(|(_, id, _)| *id == asset_id)
            .map(|(bytes, _, kind)| (bytes.clone(), *kind))
    });
    let (bytes, kind) = match registered {
        Some(found) => found,
        None => {
            let Some(set_aside) = LAZY.with_borrow(|lazy| {
                lazy.iter()
                    .find(|(_, id, _)| *id == asset_id)
                    .map(|(bytes, _, kind)| (*bytes, *kind))
            }) else {
                return false;
            };
            let bytes = AssetBytes::Static(set_aside.0);
            REGISTERED.with_borrow_mut(|registered| {
                registered.push((bytes.clone(), asset_id, set_aside.1));
            });
            (bytes, set_aside.1)
        }
    };
    QUEUE.with_borrow_mut(|queue| {
        if !queue.iter().any(|pending| pending.asset_id == asset_id) {
            queue.push(PendingAsset {
                asset_id,
                kind,
                bytes,
            });
        }
    });
    // A release of the same id still waiting would follow the registration in the batch
    // and take the font straight back out.
    RELEASES.with_borrow_mut(|releases| releases.retain(|id| *id != asset_id));
    true
}

/// Registers bytes this process built or read rather than bytes it was compiled with.
///
/// A gradient is worked out at run time and a page's `@font-face` file is read at run time,
/// so there is no `include_bytes!` to point at. The registry takes the bytes and keeps them
/// until the asset is released with [`release_asset`] or [`release_owned`], and then drops
/// them: a font let go of is not kept for the life of the process.
///
/// The content comparison runs first, so building the same gradient on every render keeps
/// one copy. Only bytes nobody has registered before are kept.
pub fn register_owned(kind: AssetKind, bytes: Vec<u8>) -> u32 {
    if let Some(id) = REGISTERED.with_borrow(|registered| id_of_content(registered, &bytes)) {
        keep_until_released(id);
        return id;
    }
    register(kind, AssetBytes::Owned(Arc::from(bytes)))
}

/// The id these bytes were registered under, by address first and by content after.
///
/// Address first because that is the answer almost every time and it costs a comparison.
/// Content after because the same picture really can arrive at two addresses: a `const`
/// holding a reference is inlined at each use, and each use can get an allocation of its
/// own, so a catalogue written as a `const` array hands out two pointers to one file and
/// the shop registers the same cover twice under two ids. The full comparison only runs
/// when the address misses, which is once per new picture and never in the steady state.
fn registered_id(registered: &[(AssetBytes, u32, AssetKind)], bytes: &'static [u8]) -> Option<u32> {
    registered
        .iter()
        .find(|(known, _, _)| known.is(bytes))
        .map(|(_, id, _)| *id)
        .or_else(|| id_of_content(registered, bytes))
}

fn id_of_content(registered: &[(AssetBytes, u32, AssetKind)], bytes: &[u8]) -> Option<u32> {
    registered
        .iter()
        .find(|(known, _, _)| **known == *bytes)
        .map(|(_, id, _)| *id)
}

/// Lets go of bytes registered with [`register_owned`] (or [`asset`]), so the Renderer
/// drops its copy.
///
/// A screen that builds its pictures at run time, a picture per colour an icon is drawn
/// in for example, would otherwise grow the Renderer's cache for the life of the app.
/// The bytes leave the registry, and bytes it was handed by [`register_owned`] are dropped
/// with it, so registering the same bytes again gives a new id and sends them again. The release goes out on the next batch, as [`crate::release_brush`]
/// sends one. Returns false, and sends nothing, for an id that is not registered as
/// `kind` or was already released. Releasing a picture a node still draws is the caller's
/// mistake, reported by the Renderer as a protocol error rather than a crash.
///
/// Where the same bytes can be shown by another part of the application, use [`hold`]: this
/// takes them from everyone who only registered them. An [`AssetHold`] keeps them.
pub fn release_owned(asset_id: u32, kind: AssetKind) -> bool {
    release(asset_id, kind)
}

/// Runs `compose`, and sends every font set aside by [`lazy_asset`] with the batch it makes.
///
/// A picture drawn without a window is one batch, and the Host is gone when the Renderer finds
/// that it needs a font, so there is nobody left to ask. The fonts stay set aside: a window's
/// Host on this thread still keeps them until its Renderer asks.
pub(crate) fn with_lazy_sent<T>(compose: impl FnOnce() -> T) -> T {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            LAZY_SENT.set(false);
        }
    }
    LAZY_SENT.set(true);
    let _reset = Reset;
    compose()
}

/// Queues the fonts set aside that no registration has sent already.
fn queue_lazy() {
    REGISTERED.with_borrow(|registered| {
        LAZY.with_borrow(|lazy| {
            QUEUE.with_borrow_mut(|queue| {
                queue.extend(
                    lazy.iter()
                        .filter(|(_, id, _)| !registered.iter().any(|(_, known, _)| known == id))
                        .map(|&(bytes, asset_id, kind)| PendingAsset {
                            asset_id,
                            kind,
                            bytes: AssetBytes::Static(bytes),
                        }),
                );
            });
        });
    });
}

/// Hands every queued registration to `emit` and empties the queue.
///
/// The buffer is moved out and put back, so the steady state, where nothing new has been
/// registered, touches an empty `Vec` and allocates nothing.
pub(crate) fn drain(mut emit: impl FnMut(&PendingAsset)) {
    if LAZY_SENT.get() {
        queue_lazy();
    }
    let mut taken = QUEUE.with_borrow_mut(std::mem::take);
    if taken.is_empty() {
        return;
    }
    for pending in &taken {
        emit(pending);
    }
    taken.clear();
    QUEUE.with_borrow_mut(|queue| {
        if queue.is_empty() {
            *queue = taken;
        }
    });
}

/// Lets go of one registration and queues the release for the Renderer.
///
/// Returns whether anything was released: false for an id that was never registered or
/// was already released, and for one that only holds keep. With holds left the bytes stay,
/// and the last of those sends the release. A registration still waiting for its batch is simply dropped,
/// because the Renderer never heard of it and a release for it would be a protocol error.
/// The id is not handed out again, so a copy of the old `Paint` stays a dangling name
/// (reported as a protocol error) and never silently names a different asset.
pub(crate) fn release(asset_id: u32, kind: AssetKind) -> bool {
    let registered = REGISTERED.with_borrow(|registered| {
        registered
            .iter()
            .any(|(_, id, known)| *id == asset_id && *known == kind)
    });
    if !registered {
        return false;
    }
    let held = HELD.with_borrow_mut(|held| {
        held.iter_mut()
            .find(|entry| entry.asset_id == asset_id)
            .map(|entry| std::mem::take(&mut entry.standing))
    });
    if let Some(was_standing) = held {
        return was_standing;
    }
    forget(asset_id);
    true
}

/// Takes a registration out and tells the Renderer, if the Renderer ever heard of it.
///
/// A hold kept in a thread's own storage is dropped as the thread ends, and by then any of
/// these lists may be gone, in no order to rely on. One that is gone has nothing to give back,
/// and asking for it any other way would end the process.
fn forget(asset_id: u32) {
    let _ = REGISTERED.try_with(|registered| {
        registered.borrow_mut().retain(|(_, id, _)| *id != asset_id);
    });
    let was_waiting = QUEUE.try_with(|queue| {
        let mut queue = queue.borrow_mut();
        let before = queue.len();
        queue.retain(|pending| pending.asset_id != asset_id);
        queue.len() != before
    });
    if was_waiting != Ok(true) {
        let _ = RELEASES.try_with(|releases| releases.borrow_mut().push(asset_id));
    }
}

/// Lets go of a registered font or picture, so the Renderer drops its copy.
///
/// ```ignore
/// let codicon = asset(AssetKind::Font, CODICON);
/// // ... the editor closes and nothing draws with it any more:
/// release_asset(codicon);
/// ```
///
/// The release rides out on the next batch as `ReleaseAsset`. Returns false for an id that
/// was never registered or was already released, and for one that only an [`AssetHold`] keeps.
/// While a hold is left the bytes stay. A registration still waiting for its batch
/// is dropped instead, because the Renderer never heard of it. The id is not handed out
/// again: text that still names it falls back to the next font in its list, and the
/// Renderer reports a protocol error once. Registering the same bytes again gives a new id.
///
/// A font set aside with [`lazy_asset`] keeps its id and its bytes on the Host. Released
/// once it was sent, it goes out again under the same id when the Renderer next asks for
/// it. Released before it was ever asked for, it has nothing to let go of and returns false.
pub fn release_asset(asset_id: AssetId) -> bool {
    let kind = REGISTERED.with_borrow(|registered| {
        registered
            .iter()
            .find(|(_, id, _)| *id == asset_id)
            .map(|(_, _, kind)| *kind)
    });
    match kind {
        Some(kind) => release(asset_id, kind),
        None => false,
    }
}

/// Hands every queued release to `emit` and empties the queue.
pub(crate) fn drain_releases(mut emit: impl FnMut(u32)) {
    let mut taken = RELEASES.with_borrow_mut(std::mem::take);
    if taken.is_empty() {
        return;
    }
    for asset_id in &taken {
        emit(*asset_id);
    }
    taken.clear();
    RELEASES.with_borrow_mut(|releases| {
        if releases.is_empty() {
            *releases = taken;
        }
    });
}

/// What one thread has registered, for the thread the UI runs on to take over.
///
/// Bytes that live for the whole program or are shared, ids and kinds, so it can go to
/// another thread.
pub(crate) struct Registrations {
    registered: Vec<(AssetBytes, u32, AssetKind)>,
    lazy: Vec<(&'static [u8], u32, AssetKind)>,
    last_id: u32,
}

/// What this thread has registered so far.
///
/// An application registers its window's icon and its theme's fonts while it builds what it
/// launches with, which is before there is a UI, and the theme and the window then name
/// them by id. Where the Host makes the UI thread, that was a different thread from the
/// one the UI is about to run on, and a registry kept per thread would leave those ids
/// naming nothing there, or naming whatever the UI registered first.
pub(crate) fn registrations() -> Registrations {
    Registrations {
        registered: REGISTERED.with_borrow(Clone::clone),
        lazy: LAZY.with_borrow(Clone::clone),
        last_id: LAST_ID.get(),
    }
}

/// Makes another thread's registrations this thread's, ids unchanged, if this thread has
/// registered nothing of its own. The Host that starts here then tells the Renderer all of
/// them (`requeue_all`), and the next id handed out here follows the last one handed out
/// there.
pub(crate) fn adopt(registrations: Registrations) {
    if LAST_ID.get() != 0 {
        return;
    }
    LAST_ID.set(registrations.last_id);
    REGISTERED.with_borrow_mut(|registered| *registered = registrations.registered);
    LAZY.with_borrow_mut(|lazy| *lazy = registrations.lazy);
    requeue_all();
}

/// Forgets every registration and every id. Used between tests.
#[doc(hidden)]
pub fn reset_assets() {
    REGISTERED.with_borrow_mut(Vec::clear);
    QUEUE.with_borrow_mut(Vec::clear);
    RELEASES.with_borrow_mut(Vec::clear);
    LAZY.with_borrow_mut(Vec::clear);
    HELD.with_borrow_mut(Vec::clear);
    LAST_ID.set(0);
}

/// Queues every registration again, for a Renderer that has not been told any of them.
///
/// What a new `Host` does instead of forgetting them. A new Host means a Renderer whose
/// cache is empty, so an id handed out before it names nothing over there, and the cure
/// for that is to say all of them again rather than to drop them.
///
/// Dropping them was wrong in a way that only shows on the screen. A theme names its fonts
/// by id and a window names its icon by id, and both are built by the caller before the
/// Host is made out of them: the ids travelled and the bytes they named had been thrown
/// away, so the window wore no icon and the screen was set in the machine's own face while
/// every batch looked correct.
///
/// Ids do not move. The same bytes keep the id they were given, which is what lets a theme
/// built before this still name the right thing after it.
pub(crate) fn requeue_all() {
    let all: Vec<PendingAsset> = REGISTERED.with_borrow(|registered| {
        registered
            .iter()
            .map(|(bytes, asset_id, kind)| PendingAsset {
                asset_id: *asset_id,
                kind: *kind,
                bytes: bytes.clone(),
            })
            .collect()
    });
    // A new Renderer never held what was released, so telling it would be an error.
    RELEASES.with_borrow_mut(Vec::clear);
    if all.is_empty() {
        return;
    }
    QUEUE.with_borrow_mut(|queue| {
        // Anything already waiting is in `all` as well, because everything queued was
        // registered. Replacing rather than appending is what keeps it sent once.
        *queue = all;
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Releasing a brush: a release reaches the Renderer once, a registration
    /// that never left is dropped silently, and ids are never reused.
    #[test]
    fn fr23_released_brush_ids_are_sent_once_and_never_reused() {
        reset_assets();
        let kept = register_owned(AssetKind::Brush, vec![1, 2, 3]);
        let sent = register_owned(AssetKind::Brush, vec![4, 5, 6]);
        drain(|_| {});
        let waiting = register_owned(AssetKind::Brush, vec![7, 8, 9]);

        assert!(release(sent, AssetKind::Brush));
        assert!(release(waiting, AssetKind::Brush));
        assert!(
            !release(sent, AssetKind::Brush),
            "second release is a no-op"
        );
        assert!(!release(kept, AssetKind::Png), "wrong kind is not released");

        let mut released = Vec::new();
        drain_releases(|id| released.push(id));
        assert_eq!(released, [sent], "only the registration the Renderer saw");
        drain(|pending| panic!("nothing should be waiting, found {}", pending.asset_id));

        let again = register_owned(AssetKind::Brush, vec![4, 5, 6]);
        assert!(again > waiting, "a released id is not handed out again");
        reset_assets();
    }
}
