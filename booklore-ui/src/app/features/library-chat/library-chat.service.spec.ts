import {APP_BASE_HREF} from '@angular/common';
import {provideHttpClient} from '@angular/common/http';
import {HttpTestingController, provideHttpClientTesting} from '@angular/common/http/testing';
import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {afterEach, beforeEach, describe, expect, it} from 'vitest';
import {API_CONFIG} from '../../core/config/api-config';
import {LibraryChatService} from './library-chat.service';

describe('LibraryChatService', () => {
  let service: LibraryChatService;
  let http: HttpTestingController;
  const chunkId = 'ff038d77-6aa7-48b8-8443-f5a3fd13a738';
  const url = `${API_CONFIG.BASE_URL}/api/v1/libraries/7/chat`;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
        {provide: APP_BASE_HREF, useValue: '/books/'}
      ]
    });
    service = TestBed.inject(LibraryChatService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('posts the conversation and resolves the source in the same library', () => {
    const body = {question: 'rabbit', history: [], sourceIds: []};
    service.ask(7, body).subscribe();
    const request = http.expectOne({method: 'POST', url});
    expect(request.request.body).toEqual(body);
    request.flush({answer: 'Alice', citations: []});
    service.source(7, chunkId).subscribe();
    http.expectOne({method: 'GET', url: url + '/sources/' + chunkId}).flush({bookId: 42});
  });

  it('preserves the deployment base and leaves file selection to authorized source lookup', () => {
    const link = service.readerUrl(7, {
      bookId: 42, bookFileId: 81, chunkId, sourceIndex: 1, chapterTitle: 'I', bookTitle: 'Alice', excerpt: 'rabbit'
    });
    expect(link).toBe(`/books/ebook-reader/book/42?cite=${chunkId}&library=7`);
  });
});
