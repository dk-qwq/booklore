import {Location} from '@angular/common';
import {HttpClient} from '@angular/common/http';
import {inject, Injectable} from '@angular/core';
import {Router} from '@angular/router';
import {API_CONFIG} from '../../core/config/api-config';
import {ChatRequest, ChatResponse, Citation, SourceResponse} from './library-chat.model';

@Injectable({providedIn: 'root'})
export class LibraryChatService {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);
  private readonly location = inject(Location);

  private url(id: number) {
    return `${API_CONFIG.BASE_URL}/api/v1/libraries/${id}/chat`;
  }

  ask(id: number, request: ChatRequest) {
    return this.http.post<ChatResponse>(this.url(id), request);
  }

  source(id: number, chunkId: string) {
    return this.http.get<SourceResponse>(`${this.url(id)}/sources/${encodeURIComponent(chunkId)}`);
  }

  readerUrl(library: number, citation: Citation): string {
    const tree = this.router.createUrlTree(['/ebook-reader/book', citation.bookId], {
      queryParams: {cite: citation.chunkId, library}
    });
    return this.location.prepareExternalUrl(this.router.serializeUrl(tree));
  }
}
