import {SourceResponse} from '../../../library-chat/library-chat.model';

// EPUB libraries may return paths relative to the OPF or to the archive root.
function path(href: string): string {
  const raw = href.split('#')[0].replace(/^(\.\/|\/)+/, '');
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}

export function citationSection(ids: string[], source: SourceResponse): number {
  const {sectionHref, spineIndex} = source.locator;
  if (!sectionHref) return Number.isInteger(spineIndex) && spineIndex >= 0 && spineIndex < ids.length ? spineIndex : -1;
  const expected = path(sectionHref);
  if (!expected) return -1;
  const matches = ids.map((id, index) => ({id: path(id), index}))
    .filter(({id}) => id === expected || id.endsWith('/' + expected));
  if (matches.length === 1) return matches[0].index;
  return matches.find(m => m.index === spineIndex)?.index ?? -1;
}

const blocks = new Set(('body p div h1 h2 h3 h4 h5 h6 section article aside header footer blockquote ' +
  'ol ul li dl dt dd table tr td th tbody thead tfoot pre figure figcaption hr main address form').split(' '));
const skipped = new Set(['script', 'style', 'nav', 'iframe', 'object', 'svg', 'rt', 'rp']);

interface Position {
  node: Text;
  offset: number;
}

// Mirror EpubChunkExtractor's normalized UTF-16 offsets without modifying the
// document. CFI generation needs the original text nodes, including inline tags.
export function citationRange(doc: Document, source: SourceResponse): Range | null {
  const {paragraphIndex, startOffset, endOffset, anchorText, prefix, suffix} = source.locator;
  const excerpt = source.excerpt;
  if (!excerpt || !anchorText || !excerpt.includes(anchorText)) return null;
  let paragraph = 0;
  let text = '';
  let positions: Position[] = [];
  let space = false;
  const candidates: Range[] = [];
  let verified: Range | null = null;

  function flush() {
    if (/[\p{L}\p{N}]/u.test(text)) {
      for (let start = text.indexOf(excerpt); start >= 0; start = text.indexOf(excerpt, start + 1)) {
        const end = start + excerpt.length;
        const anchor = text.indexOf(anchorText, start);
        if (!text.slice(0, anchor).trimEnd().endsWith(prefix) ||
            !text.slice(anchor + anchorText.length).trimStart().startsWith(suffix)) continue;
        const first = positions[start];
        const last = positions[end - 1];
        const range = doc.createRange();
        range.setStart(first.node, first.offset);
        range.setEnd(last.node, last.offset + 1);
        candidates.push(range);
        if (paragraph === paragraphIndex && start === startOffset && end === endOffset) verified = range;
      }
      paragraph++;
    }
    text = '';
    positions = [];
    space = false;
  }

  function visit(node: Node) {
    if (node.nodeType === Node.TEXT_NODE) {
      const value = (node as Text).data;
      for (let offset = 0; offset < value.length; offset++) {
        const char = value[offset];
        if (char === '\u200b') continue;
        if (/[\s\p{Z}]/u.test(char)) {
          space = !!text;
          continue;
        }
        const point = {node: node as Text, offset};
        if (space) {
          text += ' ';
          positions.push(point);
          space = false;
        }
        text += char;
        positions.push(point);
      }
      return;
    }
    const tag = (node as Element).localName;
    if (skipped.has(tag)) return;
    if (tag === 'br') space = !!text;
    if (blocks.has(tag)) flush();
    node.childNodes.forEach(visit);
    if (blocks.has(tag)) flush();
  }

  if (doc.body) visit(doc.body);
  return verified ?? (candidates.length === 1 ? candidates[0] : null);
}
