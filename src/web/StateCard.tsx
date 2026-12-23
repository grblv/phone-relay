import styled from '@emotion/styled';
import type { ReactNode } from 'react';
import { ToneIcon, type Tone } from './StatusLine.js';
import { Card } from './ui.js';

/** The one thing on the page while there is nothing else to show. */
export function CentredCard({
  title,
  tone,
  children,
  action,
}: {
  title: string;
  tone: Tone;
  children: ReactNode;
  action?: ReactNode;
}) {
  return (
    <Ask>
      <Round>
        <ToneIcon tone={tone} size={42} />
      </Round>
      <CardTitle>{title}</CardTitle>
      <p>{children}</p>
      {action}
    </Ask>
  );
}

export const CardTitle = styled.h2({
  margin: 0,
  fontSize: 26,
  fontWeight: 600,
  lineHeight: 1.25,
});
const Ask = styled(Card)({
  width: '100%',
  maxWidth: 520,
  display: 'grid',
  justifyItems: 'center',
  padding: '44px 48px',
  borderRadius: 28,
  textAlign: 'center',
  '& > p': {
    margin: '10px 0 0',
    maxWidth: '25em',
    color: 'var(--muted-foreground)',
    fontSize: 16,
    overflowWrap: 'anywhere',
  },
  '& > [role="img"]': { marginTop: 20 },
  '& > button': { marginTop: 24 },
});
const Round = styled.div({
  display: 'grid',
  placeItems: 'center',
  width: 92,
  height: 92,
  marginBottom: 22,
  borderRadius: '50%',
  background: 'var(--soft)',
  color: 'var(--soft-foreground)',
});
