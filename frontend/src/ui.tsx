import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { ApiError, getUser } from './api';

// ---------------------------------------------------------------- data loading

export function useLoad<T>(load: () => Promise<T>, deps: unknown[] = []) {
  const [data, setData] = useState<T | undefined>();
  const [error, setError] = useState<unknown>();
  const [loading, setLoading] = useState(true);
  const seq = useRef(0);
  const run = useCallback(() => {
    const my = ++seq.current;
    setLoading(true);
    load().then(
      (d) => { if (my === seq.current) { setData(d); setError(undefined); setLoading(false); } },
      (e) => { if (my === seq.current) { setError(e); setLoading(false); } },
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, getUser()]);
  useEffect(run, [run]);
  return { data, error, loading, reload: run, setData };
}

// ---------------------------------------------------------------- notifications

type Note = { kind: 'ok' | 'err'; text: string; id: number };
let listeners: ((n: Note) => void)[] = [];
let nid = 0;

export function notify(text: string, kind: 'ok' | 'err' = 'ok') {
  const n = { kind, text, id: ++nid };
  listeners.forEach((l) => l(n));
}

export function notifyError(e: unknown) {
  notify(errorText(e), 'err');
}

export function Toasts() {
  const [notes, setNotes] = useState<Note[]>([]);
  useEffect(() => {
    const l = (n: Note) => {
      setNotes((x) => [...x, n]);
      setTimeout(() => setNotes((x) => x.filter((y) => y.id !== n.id)), n.kind === 'err' ? 7000 : 3500);
    };
    listeners.push(l);
    return () => { listeners = listeners.filter((x) => x !== l); };
  }, []);
  return (
    <div className="toast">
      {notes.map((n) => <div key={n.id} className={n.kind === 'err' ? 'err' : 'okmsg'}>{n.text}</div>)}
    </div>
  );
}

export function errorText(e: unknown): string {
  if (e instanceof ApiError) return `${e.code}: ${e.message}`;
  if (e instanceof Error) return e.message;
  return String(e);
}

export function ErrorBox({ error }: { error: unknown }) {
  if (!error) return null;
  const fe = error instanceof ApiError ? error.errors : [];
  return (
    <div className="err">
      {errorText(error)}
      {fe.length > 0 && <ul>{fe.map((f, i) => <li key={i}><b>{f.field}</b>: {f.message}</li>)}</ul>}
    </div>
  );
}

// ---------------------------------------------------------------- layout bits

export function Kpi({ label, value, sub, subClass }: { label: string; value: ReactNode; sub?: ReactNode; subClass?: string }) {
  return (
    <div className="card kpi">
      <div className="l">{label}</div>
      <div className="v">{value}</div>
      {sub !== undefined && <div className={`d ${subClass ?? ''}`}>{sub}</div>}
    </div>
  );
}

export function Modal({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  return (
    <div className="modal-bg" onClick={onClose}>
      <div className="modal" onClick={(e) => e.stopPropagation()}>
        <div className="row"><h3>{title}</h3><span className="sp" /><button className="btn sm" onClick={onClose}>Close</button></div>
        {children}
      </div>
    </div>
  );
}

export function Loading({ what = 'Loading' }: { what?: string }) {
  return <div className="empty">{what}…</div>;
}

/** Wraps an async action with a busy flag and error toast. */
export function useAction() {
  const [busy, setBusy] = useState(false);
  const run = useCallback(async <T,>(fn: () => Promise<T>, ok?: string): Promise<T | undefined> => {
    setBusy(true);
    try {
      const r = await fn();
      if (ok) notify(ok);
      return r;
    } catch (e) {
      notifyError(e);
      return undefined;
    } finally {
      setBusy(false);
    }
  }, []);
  return { busy, run };
}
