# conversation

A window of 1280 by 800 dp with a list of projects and a conversation of 400 messages: text in
two scripts, code and large pictures. It reads itself through from the first message to the last
and back, prints `conversation: at rest` and then changes nothing. The memory report measures it
beside `blank-window`: the difference is what an application's content costs.

`CONVERSATION_WITHOUT` leaves parts out, separated by commas: `pictures`, `korean`, `reading`.
Two runs then say what the part between them costs.

On Windows, `DXC_METRICS=memory` makes the renderer say every ten seconds what its caches and its
heap hold. With `DXC_MEMORY_RELEASE_AT=60` it then lets go of them one after another, 60 seconds
after the window opened, and prints what the process holds after each.

It is built as `blank-window` is; see the README there.
