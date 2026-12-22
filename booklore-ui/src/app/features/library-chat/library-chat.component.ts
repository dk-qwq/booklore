import {Component, ElementRef, inject, input, OnChanges, OnDestroy, SimpleChanges, output, signal, viewChild} from '@angular/core';
import {FormsModule} from '@angular/forms';
import {TranslocoDirective} from '@jsverse/transloco';
import {Subscription} from 'rxjs';
import {UrlHelperService} from '../../shared/service/url-helper.service';
import {ChatRequest, ChatTurn, Citation} from './library-chat.model';
import {LibraryChatService} from './library-chat.service';

interface Message extends ChatTurn {
  citations?: (Citation & {cover: string; url: string; parts: string[]})[];
  insufficient?: boolean;
}

@Component({
  selector: 'app-library-chat',
  imports: [FormsModule, TranslocoDirective],
  templateUrl: './library-chat.component.html',
  styleUrl: './library-chat.component.scss'
})
export class LibraryChatComponent implements OnChanges, OnDestroy {
  readonly libraryId = input.required<number>();
  readonly libraryName = input.required<string>();
  readonly closed = output<void>();
  readonly messages = signal<Message[]>([]);
  readonly draft = signal('');
  readonly loading = signal(false);
  readonly error = signal('');
  private readonly service = inject(LibraryChatService);
  private readonly urls = inject(UrlHelperService);
  private readonly flow = viewChild<ElementRef<HTMLElement>>('flow');
  private request?: Subscription;
  private failed?: ChatRequest;

  ngOnChanges(changes: SimpleChanges) {
    if (changes['libraryId']) this.clear();
  }

  ngOnDestroy() {
    this.request?.unsubscribe();
  }

  clear() {
    this.request?.unsubscribe();
    this.failed = undefined;
    this.loading.set(false);
    this.error.set('');
    this.draft.set('');
    this.messages.set([]);
  }

  keydown(event: KeyboardEvent) {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      this.send();
    }
  }

  send(text = this.draft()) {
    const question = text.trim();
    if (!question || this.loading() || question.length > 2000) return;
    const completed = this.failed ? this.messages().slice(0, -1) : this.messages();
    const history = completed.slice(-6).map(({role, content}) => ({role, content: content.slice(0, 4000)}));
    const sourceIds = completed.at(-1)?.citations?.slice(0, 10).map(c => c.chunkId) ?? [];
    this.messages.set([...completed, {role: 'user', content: question}]);
    this.draft.set('');
    this.ask({question, history, sourceIds});
  }

  retry() {
    if (this.failed && !this.loading()) this.ask(this.failed);
  }

  private ask(request: ChatRequest) {
    this.loading.set(true);
    this.error.set('');
    this.scroll();
    const id = this.libraryId();
    this.request = this.service.ask(id, request).subscribe({
      next: response => {
        this.failed = undefined;
        const citations = response.insufficientEvidence ? [] : (response.citations ?? []).map(c => ({
          ...c, cover: this.urls.getDirectThumbnailUrl(c.bookId), url: this.service.readerUrl(id, c),
          parts: this.highlight(c.excerpt, request.question)
        }));
        this.messages.update(list => [...list, {
          role: 'assistant', content: response.answer, citations, insufficient: response.insufficientEvidence
        }]);
        this.loading.set(false);
        this.scroll(true);
      },
      error: err => {
        this.failed = request;
        this.loading.set(false);
        this.error.set(err.status === 403 ? 'denied' : err.status === 503 ? 'unavailable' : 'failed');
        this.scroll();
      }
    });
  }

  // Highlight only literal text from the question, never invented matches.
  private highlight(text: string, question: string): string[] {
    const terms = [question, ...(question.match(/[\p{L}\p{N}]{2,}/gu) ?? [])];
    const match = terms.sort((a, b) => b.length - a.length).find(term => text.includes(term));
    if (!match) return [text];
    const at = text.indexOf(match);
    return [text.slice(0, at), match, text.slice(at + match.length)];
  }

  private scroll(answer = false) {
    requestAnimationFrame(() => {
      const el = this.flow()?.nativeElement;
      if (!el) return;
      const heading = answer ? el.querySelector('.author.latest') : null;
      el.scrollTop = heading ? el.scrollTop + heading.getBoundingClientRect().top - el.getBoundingClientRect().top - 12 : el.scrollHeight;
    });
  }
}
