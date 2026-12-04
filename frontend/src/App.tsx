import { createContext, useContext, useEffect, useState, type ReactElement } from 'react';
import { api, getUser, setUser, type Me } from './api';
import { navigate, useRoute } from './router';
import { ErrorBox, Toasts, useLoad } from './ui';
import Dashboard from './pages/Dashboard';
import ChangeRequests from './pages/ChangeRequests';
import ChangeRequestDetail from './pages/ChangeRequestDetail';
import Approvals from './pages/Approvals';
import Contracts from './pages/Contracts';
import Simulation from './pages/Simulation';
import PriceLookup from './pages/PriceLookup';
import Guardrails from './pages/Guardrails';
import Audit from './pages/Audit';
import Users from './pages/Users';

const MeContext = createContext<Me | undefined>(undefined);

export function useMe(): Me {
  const me = useContext(MeContext);
  if (!me) throw new Error('No user');
  return me;
}

export function hasRole(me: Me, role: string): boolean {
  return me.roles.includes(role) || (me.roles.includes('pricing.admin') && role !== 'pricing.approver');
}

const NAV: { sec: string; items: { to: string; label: string; match: string }[] }[] = [
  { sec: 'Overview', items: [{ to: '/', label: 'Dashboard', match: '' }] },
  { sec: 'Authoring', items: [
    { to: '/change-requests', label: 'Change requests', match: 'change-requests' },
    { to: '/approvals', label: 'Approvals', match: 'approvals' },
    { to: '/contracts', label: 'Contracts', match: 'contracts' },
  ] },
  { sec: 'Analysis', items: [
    { to: '/simulation', label: 'Simulation', match: 'simulation' },
    { to: '/lookup', label: 'Price lookup & trace', match: 'lookup' },
  ] },
  { sec: 'Administration', items: [
    { to: '/guardrails', label: 'Guardrails', match: 'guardrails' },
    { to: '/audit', label: 'Audit trail', match: 'audit' },
    { to: '/users', label: 'Users & roles', match: 'users' },
  ] },
];

const TITLES: Record<string, [string, string]> = {
  '': ['Overview', 'Pricing Dashboard'],
  'change-requests': ['Authoring', 'Change requests'],
  approvals: ['Authoring', 'Approval inbox'],
  contracts: ['Authoring', 'Contracts'],
  simulation: ['Analysis', 'Price simulation'],
  lookup: ['Analysis', 'Price lookup & explain'],
  guardrails: ['Administration', 'Guardrail policies'],
  audit: ['Administration', 'Audit trail'],
  users: ['Administration', 'Users, roles & data scopes'],
};

export default function App() {
  const route = useRoute();
  const [user, setU] = useState(getUser());
  const users = useLoad(() => api.get<any[]>('/v1/dev/users'), []);
  const me = useLoad(() => api.get<Me>('/v1/me'), [user]);
  const section = route.parts[0] ?? '';
  const [crumb, title] = TITLES[section] ?? ['', 'Not found'];

  useEffect(() => { document.title = `${title} — Pricing`; }, [title]);

  const switchUser = (u: string) => {
    setUser(u);
    setU(u);
  };

  let page: ReactElement;
  switch (section) {
    case '': page = <Dashboard />; break;
    case 'change-requests': page = route.parts[1] ? <ChangeRequestDetail id={route.parts[1]} /> : <ChangeRequests />; break;
    case 'approvals': page = <Approvals />; break;
    case 'contracts': page = <Contracts selected={route.parts[1]} />; break;
    case 'simulation': page = <Simulation initial={route.query.get('sim') ?? undefined} crId={route.query.get('cr') ?? undefined} />; break;
    case 'lookup': page = <PriceLookup />; break;
    case 'guardrails': page = <Guardrails />; break;
    case 'audit': page = <Audit />; break;
    case 'users': page = <Users />; break;
    default: page = <div className="card empty">Page not found</div>;
  }
  const isDetail = section === 'change-requests' && route.parts[1];

  return (
    <div className="app">
      <nav className="side">
        <div className="logo"><i />Pricing Console</div>
        {NAV.map((g) => (
          <div key={g.sec}>
            <div className="sec">{g.sec}</div>
            {g.items.map((it) => (
              <a key={it.to} className={section === it.match ? 'on' : ''} onClick={() => navigate(it.to)}>{it.label}</a>
            ))}
          </div>
        ))}
      </nav>
      <main>
        <div className="crumb">
          Home › {crumb}{crumb && ' › '}{isDetail ? <><a onClick={() => navigate('/change-requests')} style={{ cursor: 'pointer' }}>Change requests</a> › {route.parts[1]}</> : title}
        </div>
        <header className="top">
          <h1>{isDetail ? route.parts[1] : title}</h1>
          <div className="who row">
            <select value={user} onChange={(e) => switchUser(e.target.value)} title="Development sign-in: act as another user">
              {(users.data ?? [{ username: user, title: '' }]).map((u: any) => (
                <option key={u.username} value={u.username}>{u.username} · {u.title}</option>
              ))}
            </select>
            <span className="b info">DEV</span>
          </div>
        </header>
        {me.error ? <ErrorBox error={me.error} /> : me.data ? (
          <MeContext.Provider value={me.data}>
            <div key={user + section + (route.parts[1] ?? '')}>{page}</div>
          </MeContext.Provider>
        ) : null}
      </main>
      <Toasts />
    </div>
  );
}
