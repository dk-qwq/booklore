export interface ChatTurn {
  role: 'user' | 'assistant';
  content: string;
}

export interface ChatRequest {
  question: string;
  history: ChatTurn[];
  sourceIds: string[];
}

export interface BookExcerpt {
  bookId: number;
  bookFileId: number;
  bookTitle: string;
  chapterTitle: string;
  excerpt: string;
}

export interface Citation extends BookExcerpt {
  sourceIndex: number;
  chunkId: string;
}

export interface ChatResponse {
  answer: string;
  insufficientEvidence: boolean;
  citations: Citation[];
  rewrittenQuery: string;
}

export interface SourceLocator {
  spineIndex: number;
  sectionHref: string | null;
  paragraphIndex: number;
  startOffset: number;
  endOffset: number;
  anchorText: string;
  prefix: string;
  suffix: string;
}

export interface SourceResponse extends BookExcerpt {
  locator: SourceLocator;
}
