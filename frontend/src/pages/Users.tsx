import { api } from '../api';
import { useMe } from '../App';
import { dt } from '../format';
import { ErrorBox, Loading, useLoad } from '../ui';

export default function Users() {
  const me = useMe();
  const users = useLoad(() => api.get<{ items: any[] }>('/v1/admin/users'));
  return (
    <div className="card">
      <p className="muted" style={{ marginTop: 0 }}>Roles come from Identity Provider groups. Data scopes (country / category) are attributes on the user and are enforced by the server (FR-081).
        You are signed in as <b>{me.username}</b> ({me.roles.join(', ')}).</p>
      <ErrorBox error={users.error} />
      {!users.data ? <Loading /> : (
        <table>
          <thead><tr><th>User</th><th>Title</th><th>Role(s)</th><th>Approver group</th><th>Country scope</th><th>Category scope</th><th>Last login</th></tr></thead>
          <tbody>{users.data.items.map((u) => (
            <tr key={u.username} className={u.username === me.username ? 'sel' : ''}>
              <td className="mono">{u.username}</td><td>{u.title}</td><td>{u.roles.join(', ')}</td><td>{u.approverGroups.join(', ') || '—'}</td>
              <td>{u.countryScope.join(', ')}</td><td>{u.categoryScope.join(', ')}</td><td>{u.lastLogin ? dt(u.lastLogin) : '—'}</td>
            </tr>
          ))}</tbody>
        </table>
      )}
    </div>
  );
}
