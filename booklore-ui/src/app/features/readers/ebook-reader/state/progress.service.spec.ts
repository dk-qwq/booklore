import {TestBed} from '@angular/core/testing';
import {TranslocoService} from '@jsverse/transloco';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import {ReadingSessionService} from '../../../../shared/service/reading-session.service';
import {BookPatchService} from '../../../book/service/book-patch.service';
import {ReaderViewManagerService} from '../core/view-manager.service';
import {ReaderAnnotationHttpService} from '../features/annotations/annotation.service';
import {ReaderBookmarkService} from '../features/bookmarks/bookmark.service';
import {ReaderStateService} from './reader-state.service';
import {ReaderProgressService} from './progress.service';

describe('Citation reading progress', () => {
  const saveEpubProgress = vi.fn();
  const sessions = {
    startSession: vi.fn(), updateProgress: vi.fn(), endSession: vi.fn(), isSessionActive: () => true
  };
  const location = {cfi: 'citation', fraction: 0.95};
  let progress: ReaderProgressService;

  beforeEach(() => {
    vi.clearAllMocks();
    TestBed.configureTestingModule({providers: [
      ReaderProgressService,
      {provide: BookPatchService, useValue: {saveEpubProgress}},
      {provide: ReadingSessionService, useValue: sessions},
      {provide: TranslocoService, useValue: {}},
      {provide: ReaderViewManagerService, useValue: {}},
      {provide: ReaderStateService, useValue: {currentState: {flow: 'scrolled'}}},
      {provide: ReaderAnnotationHttpService, useValue: {}},
      {provide: ReaderBookmarkService, useValue: {updateCurrentPosition: vi.fn()}}
    ]});
    progress = TestBed.inject(ReaderProgressService);
  });

  it('displays the preview and subsequent reflows without recording a reading session', () => {
    progress.initialize(1, 'EPUB', 2, true);
    progress.handleRelocateEvent(location);
    expect(progress.currentCfi).toBe('citation');
    progress.onNavigation('anchor');
    progress.handleRelocateEvent({cfi: 'reflow', fraction: 0.96});
    progress.endSession();
    expect(saveEpubProgress).not.toHaveBeenCalled();
    expect(sessions.startSession).not.toHaveBeenCalled();
    expect(sessions.updateProgress).not.toHaveBeenCalled();
    expect(sessions.endSession).not.toHaveBeenCalled();
  });

  it.each(['page', 'scroll', 'navigation', 'snap', null])('resumes saving after %s', reason => {
    progress.initialize(1, 'EPUB', 2, true);
    progress.handleRelocateEvent(location);
    progress.onNavigation(reason);
    progress.onNavigation('anchor');
    progress.handleRelocateEvent({cfi: 'next', fraction: 0.5});
    expect(saveEpubProgress).toHaveBeenCalledExactlyOnceWith(1, 'next', null, 50, 2);
    expect(sessions.startSession).toHaveBeenCalledExactlyOnceWith(1, 'EPUB', 'next', 50);
  });

  it('persists the first location of a normal open', () => {
    progress.initialize(1, 'EPUB', 2);
    progress.handleRelocateEvent(location);
    expect(saveEpubProgress).toHaveBeenCalledExactlyOnceWith(1, 'citation', null, 95, 2);
  });
});
