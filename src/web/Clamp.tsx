import styled from '@emotion/styled';
import {
  useId,
  useLayoutEffect,
  useRef,
  useState,
  type ReactNode,
} from 'react';

/** Cuts its content after six lines, with **Show more**. */
export function Clamp({ children }: { children: ReactNode }) {
  const id = useId();
  const body = useRef<HTMLDivElement>(null);
  const [expanded, setExpanded] = useState(false);
  const [overflowing, setOverflowing] = useState(false);
  // biome-ignore lint/correctness/useExhaustiveDependencies: new content is measured again.
  useLayoutEffect(() => {
    const element = body.current;
    if (!element) return;
    // Measure only while clamped: an expanded body always fits.
    const measure = () => {
      if (element.dataset.expanded === 'false')
        setOverflowing(element.scrollHeight > element.clientHeight + 1);
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, [children]);
  return (
    <>
      <Body id={id} ref={body} data-expanded={String(expanded)}>
        {children}
      </Body>
      {(overflowing || expanded) && (
        <More
          type="button"
          aria-expanded={expanded}
          aria-controls={id}
          onClick={() => setExpanded(!expanded)}
        >
          {expanded ? 'Show less' : 'Show more'}
        </More>
      )}
    </>
  );
}

const Body = styled.div({
  lineHeight: 1.45,
  overflowWrap: 'anywhere',
  '&[data-expanded="false"]': {
    maxHeight: `${6 * 1.45}em`,
    overflow: 'hidden',
  },
  '& p': { margin: 0, whiteSpace: 'pre-wrap' },
  '& a': {
    color: 'inherit',
    textUnderlineOffset: 3,
    // Text around a link must not turn its address around.
    unicodeBidi: 'isolate',
  },
});
const More = styled.button({
  minHeight: 32,
  padding: 0,
  border: 0,
  background: 'none',
  color: 'inherit',
  font: 'inherit',
  fontSize: 13.5,
  fontWeight: 600,
  cursor: 'pointer',
});
