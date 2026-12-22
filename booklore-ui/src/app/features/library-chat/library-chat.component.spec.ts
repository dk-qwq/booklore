import {ComponentFixture, TestBed} from '@angular/core/testing';
import {TranslocoTestingModule} from '@jsverse/transloco';
import {Subject} from 'rxjs';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import {UrlHelperService} from '../../shared/service/url-helper.service';
import {LibraryChatComponent} from './library-chat.component';
import {LibraryChatService} from './library-chat.service';
import {ChatResponse} from './library-chat.model';
import book from '../../../i18n/zh/book.json';

describe('Library chat', () => {
  let fixture: ComponentFixture<LibraryChatComponent>;
  let chat: LibraryChatComponent;
  let reply: Subject<ChatResponse>;
  const ask = vi.fn();
  const response: ChatResponse = {
    answer: 'Alice', insufficientEvidence: false, rewrittenQuery: '',
    citations: [{sourceIndex: 1, chunkId: 'chunk', bookId: 2, bookFileId: 3,
      bookTitle: 'Alice', chapterTitle: 'Chapter I', excerpt: 'rabbit'}]
  };

  beforeEach(() => {
    ask.mockReset().mockImplementation(() => reply = new Subject<ChatResponse>());
    TestBed.configureTestingModule({
      imports: [LibraryChatComponent, TranslocoTestingModule.forRoot({langs: {en: {book}}, preloadLangs: true})],
      providers: [
        {provide: LibraryChatService, useValue: {ask, readerUrl: () => '/reader'}},
        {provide: UrlHelperService, useValue: {getDirectThumbnailUrl: () => '/cover'}}
      ]
    });
    fixture = TestBed.createComponent(LibraryChatComponent);
    fixture.componentRef.setInput('libraryId', 7);
    fixture.componentRef.setInput('libraryName', '经典文学');
    chat = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('renders evidence and sends only the last six completed turns with the latest sources', () => {
    for (let i = 0; i < 4; i++) {
      chat.send(String(i));
      reply.next(response);
      reply.complete();
    }
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('a').target).toBe('_blank');
    chat.send('why');
    expect(ask).toHaveBeenLastCalledWith(7, {
      question: 'why', history: ['1', '2', '3'].flatMap(content =>
        [{role: 'user', content}, {role: 'assistant', content: 'Alice'}]), sourceIds: ['chunk']
    });
    reply.next({...response, insufficientEvidence: true});
    expect(chat.messages().at(-1)?.citations).toEqual([]);
  });

  it('retries the same request once without losing a new draft', () => {
    chat.send('rabbit');
    chat.draft.set('next');
    chat.send();
    expect(ask).toHaveBeenCalledTimes(1);
    reply.error({status: 503});
    chat.retry();
    expect(ask.mock.calls[0][1]).toBe(ask.mock.calls[1][1]);
    expect(chat.messages()).toHaveLength(1);
    expect(chat.draft()).toBe('next');
  });

  it('cancels pending work and clears the cached conversation across A → B → A', () => {
    chat.send('rabbit');
    fixture.componentRef.setInput('libraryId', 8);
    fixture.detectChanges();
    expect(reply.observed).toBe(false);
    reply.next(response);
    fixture.componentRef.setInput('libraryId', 7);
    fixture.detectChanges();
    expect(chat.messages()).toEqual([]);
    expect(chat.loading()).toBe(false);
  });
});
