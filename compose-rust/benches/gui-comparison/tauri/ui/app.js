'use strict';

const { invoke } = window.__TAURI__.core;
const scroller = document.getElementById('scroller');

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function form(rows) {
  const presses = new Array(rows.length).fill(0);
  rows.forEach(([name, action], index) => {
    const field = element('div', 'field');
    const label = element('label', '', name);
    const input = element('input');
    input.type = 'text';
    input.id = label.htmlFor = `field-${index}`;
    const button = element('button', '', action);
    button.type = 'button';
    button.addEventListener('click', () => {
      presses[index] += 1;
      button.textContent = `${action} (${presses[index]})`;
    });
    field.append(label, input, button);
    scroller.append(field);
  });
}

// A windowed list: rows have one height, so the ones in view follow from the scroll position.
// Returns the function that brings the rows up to date.
function list(rows, rowHeight) {
  const overscan = 3;
  const box = element('div', 'list');
  box.style.height = `${rows.length * rowHeight}px`;
  scroller.append(box);
  const shown = new Map();

  function render() {
    const top = scroller.scrollTop;
    const first = Math.max(0, Math.floor(top / rowHeight) - overscan);
    const last = Math.min(rows.length, Math.ceil((top + scroller.clientHeight) / rowHeight) + overscan);
    for (const [index, node] of shown) {
      if (index < first || index >= last) {
        node.remove();
        shown.delete(index);
      }
    }
    for (let index = first; index < last; index += 1) {
      if (shown.has(index)) continue;
      const node = element('div', 'row');
      node.style.transform = `translateY(${index * rowHeight}px)`;
      node.append(...rows[index].map((text) => element('span', '', text)));
      box.append(node);
      shown.set(index, node);
    }
  }

  render();
  scroller.addEventListener('scroll', render, { passive: true });
  window.addEventListener('resize', render);
  return render;
}

function chat(messages) {
  for (const [from, code, text] of messages) {
    const message = element('div', 'message');
    message.append(element('b', '', from), element(code ? 'pre' : 'p', '', text));
    scroller.append(message);
  }
}

// The same movement as gui_comparison_common::scroll_offset: down, and back at the end.
function scrollOffset(elapsedMs, end, speed) {
  if (end <= 0) return 0;
  const gone = ((elapsedMs / 1000) * speed) % (end * 2);
  return gone <= end ? gone : end * 2 - gone;
}

// One requestAnimationFrame callback a picture, before it is painted, and none afterwards.
function scroll({ scrollForMs, scrollSpeed }, render) {
  const frames = [];
  let start;
  let end;

  function tick(now) {
    if (start === undefined) {
      start = now;
      end = scroller.scrollHeight - scroller.clientHeight;
      invoke('scroll_start');
    } else {
      frames.push(Math.round((now - start) * 1e6));
    }
    const elapsed = now - start;
    if (elapsed >= scrollForMs) {
      invoke('scroll_done', { frames });
      return;
    }
    scroller.scrollTop = scrollOffset(elapsed, end, scrollSpeed);
    // The rows are made in the same frame as the move, so no picture shows a gap.
    if (render) render();
    requestAnimationFrame(tick);
  }

  requestAnimationFrame(tick);
}

async function main() {
  const content = await invoke('content');
  document.documentElement.style.setProperty('--text-size', `${content.textSize}px`);
  document.documentElement.style.setProperty('--row-height', `${content.rowHeight}px`);

  let render;
  if (content.screen === 'form') form(content.rows);
  if (content.screen === 'list') render = list(content.rows, content.rowHeight);
  if (content.screen === 'chat') chat(content.rows);

  // A callback before the paint, then a task after it: the earliest a page can say it has drawn.
  requestAnimationFrame(() => setTimeout(() => {
    invoke('first_frame', { ms: Date.now() });
    if (content.scroll) setTimeout(() => scroll(content, render), content.scrollAfterMs);
  }, 0));
}

main();
