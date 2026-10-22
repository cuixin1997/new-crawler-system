import { Navigate, Route, Routes, useNavigate } from 'react-router-dom';
import { Button, Stack, Typography } from '@mui/material';
import HomeIcon from '@mui/icons-material/Home';
import { getLoginUser, getToken } from './api.js';
import Login from './pages/Login.jsx';
import AdminLayout from './layouts/AdminLayout.jsx';
import UserLayout from './layouts/UserLayout.jsx';
import AdminOverview from './pages/admin/Overview.jsx';
import AdminUsers from './pages/admin/Users.jsx';
import AdminGroups from './pages/admin/Groups.jsx';
import AdminDevices from './pages/admin/Devices.jsx';
import AdminBizs from './pages/admin/Bizs.jsx';
import AdminScripts from './pages/admin/Scripts.jsx';
import AdminCollector from './pages/admin/Collector.jsx';
import UserDashboard from './pages/user/Dashboard.jsx';
import UserDataList from './pages/user/DataList.jsx';
import UserTasks from './pages/user/Tasks.jsx';
import McpAccess from './pages/user/McpAccess.jsx';

/** 登录后按权限组返回入口路径：admin 组进管理后台，其他进用户门户 */
export function homePath() {
  return getLoginUser().group === 'admin' ? '/admin/overview' : '/user/dashboard';
}

/** 未登录一律回登录页 */
function RequireLogin({ children }) {
  return getToken() ? children : <Navigate to="/login" replace />;
}

/** 管理后台仅 admin 组（且已登录）可进，否则送回登录页/用户门户 */
function RequireAdmin({ children }) {
  if (!getToken()) return <Navigate to="/login" replace />;
  return getLoginUser().group === 'admin' ? (
    children
  ) : (
    <Navigate to="/user/dashboard" replace />
  );
}

/** 404：明确的“页面不存在”，不再静默跳首页让用户摸不着头脑 */
function NotFound() {
  const nav = useNavigate();
  return (
    <Stack spacing={2} sx={{ py: 14, alignItems: 'center' }}>
      <Typography variant="h2" sx={{ fontWeight: 700 }} color="text.disabled">404</Typography>
      <Typography variant="body1" color="text.secondary">页面不存在或地址有误</Typography>
      <Button variant="contained" startIcon={<HomeIcon />} onClick={() => nav('/')}>返回首页</Button>
    </Stack>
  );
}

export default function App() {
  return (
    <Routes>
      <Route path="/login" element={<Login />} />
      <Route path="/" element={<Navigate to={homePath()} replace />} />

      <Route
        path="/admin"
        element={
          <RequireAdmin>
            <AdminLayout />
          </RequireAdmin>
        }
      >
        <Route index element={<Navigate to="overview" replace />} />
        <Route path="overview" element={<AdminOverview />} />
        <Route path="users" element={<AdminUsers />} />
        <Route path="groups" element={<AdminGroups />} />
        <Route path="tasks" element={<UserTasks />} />
        <Route path="devices" element={<AdminDevices />} />
        <Route path="bizs" element={<AdminBizs />} />
        <Route path="scripts" element={<AdminScripts />} />
        <Route path="collector" element={<AdminCollector />} />
        <Route path="mcp" element={<McpAccess />} />
      </Route>

      <Route
        path="/user"
        element={
          <RequireLogin>
            <UserLayout />
          </RequireLogin>
        }
      >
        <Route index element={<Navigate to="dashboard" replace />} />
        <Route path="dashboard" element={<UserDashboard />} />
        <Route path="data" element={<UserDataList />} />
        <Route path="tasks" element={<UserTasks />} />
        <Route path="mcp" element={<McpAccess />} />
      </Route>

      <Route path="*" element={<NotFound />} />
    </Routes>
  );
}
