import {TestBed} from '@angular/core/testing';
import {firstValueFrom} from 'rxjs';
import {describe, expect, it, vi} from 'vitest';
import {ReaderAnnotationService} from '../features/annotations/annotation-renderer.service';
import {ReaderEventService} from './event.service';
import {EpubStreamingService} from './epub-streaming.service';
import {ReaderViewManagerService} from './view-manager.service';
import {SourceResponse} from '../../../library-chat/library-chat.model';
import {citationRange, citationSection} from './citation-target';

describe('EPUB citations', () => {
  const source: SourceResponse = {
    bookId: 1, bookFileId: 2, bookTitle: 'Alice', chapterTitle: 'Chapter I', excerpt: 'white rabbit',
    locator: {spineIndex: 1, sectionHref: 'text/ch1.xhtml', paragraphIndex: 1,
      startOffset: 0, endOffset: 12, anchorText: 'white rabbit', prefix: '', suffix: ''}
  };
  const doc = new DOMParser().parseFromString(
    '<nav>white rabbit</nav><p>white rabbit</p><p>white  <b>rabbit</b></p>', 'text/html');

  it('checks the path even when the spine index is valid', () => {
    expect(citationSection(['OEBPS/text/ch1.xhtml', 'other.xhtml'], source)).toBe(0);
    expect(citationSection(['a.xhtml', 'other.xhtml'], source)).toBe(-1);
  });

  it('uses normalized offsets across inline tags to resolve repeated excerpts', () => {
    const range = citationRange(doc, source);
    expect(range?.toString()).toBe('white  rabbit');
    expect(range?.endContainer.parentElement?.localName).toBe('b');
  });

  it('declines ambiguous passages when the paragraph has changed', () => {
    expect(citationRange(doc, {...source, locator: {...source.locator, paragraphIndex: 9}})).toBeNull();
  });

  const multi: SourceResponse = {
    ...source, excerpt: 'white rabbit\n\nwhite rabbit',
    locator: {...source.locator, paragraphIndex: 0}
  };

  it('does not mistake the first anchor for the entire multi-paragraph excerpt', () => {
    expect(citationRange(doc, multi)).toBeNull();
  });

  it.each([
    [1, 'chapter', {...source, excerpt: 'removed'}],
    [0, 'missing', {...source, excerpt: 'removed'}],
    [1, 'chapter', multi],
    [0, 'missing', multi]
  ] as const)('checks section %i after fallback (%s, case %#)', async (index, result, request) => {
    TestBed.configureTestingModule({providers: [
      {provide: ReaderAnnotationService, useValue: {}},
      {provide: ReaderEventService, useValue: {}},
      {provide: EpubStreamingService, useValue: {}}
    ]});
    const manager = TestBed.inject(ReaderViewManagerService);
    const goTo = vi.fn().mockResolvedValue(undefined);
    manager['view'] = {
      book: {sections: [{id: 'cover.xhtml'}, {id: 'text/ch1.xhtml', createDocument: async () => doc}]},
      goTo, lastLocation: {index}
    };
    expect(await firstValueFrom(manager.goToSource(request))).toBe(result);
    expect(goTo).toHaveBeenCalledExactlyOnceWith(1);
  });
});
