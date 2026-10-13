import { createContext, useCallback, useContext, useRef, useState } from 'react';
import {
  Alert, Button, Dialog, DialogActions, DialogContent, DialogContentText,
  DialogTitle, Snackbar,
} from '@mui/material';

/**
 * 全局操作反馈：所有页面共用的 Toast（成功/失败提示）与确认弹窗。
 * 用法：
 *   const toast = useToast();  toast('已提交');  toast('失败原因', 'error');
 *   const confirm = useConfirm();
 *   if (await confirm({ title: '删除任务', content: '删除后不可恢复', danger: true })) { ... }
 */
const ToastCtx = createContext(() => {});
const ConfirmCtx = createContext(() => Promise.resolve(false));

export const useToast = () => useContext(ToastCtx);
export const useConfirm = () => useContext(ConfirmCtx);

export default function FeedbackProvider({ children }) {
  // ---- Toast ----
  const [toastState, setToastState] = useState(null); // { msg, severity, key }
  const timer = useRef();
  const toast = useCallback((msg, severity = 'success') => {
    setToastState({ msg, severity, key: Date.now() });
    clearTimeout(timer.current);
    timer.current = setTimeout(() => setToastState(null), 3000);
  }, []);

  // ---- Confirm ----
  const [confirmState, setConfirmState] = useState(null);
  const confirm = useCallback((opts = {}) =>
    new Promise((resolve) => {
      setConfirmState({
        open: true,
        title: '确认操作',
        confirmText: '确定',
        danger: false,
        ...opts,
        resolve,
      });
    }), []);
  const settle = (ok) => {
    confirmState.resolve(ok);
    setConfirmState((s) => ({ ...s, open: false }));
  };

  return (
    <ToastCtx.Provider value={toast}>
      <ConfirmCtx.Provider value={confirm}>
        {children}
        <Snackbar
          key={toastState?.key}
          open={!!toastState}
          autoHideDuration={3000}
          onClose={() => setToastState(null)}
          anchorOrigin={{ vertical: 'bottom', horizontal: 'center' }}
        >
          <Alert severity={toastState?.severity || 'success'} variant="filled"
            onClose={() => setToastState(null)} sx={{ minWidth: 220 }}>
            {toastState?.msg}
          </Alert>
        </Snackbar>
        <Dialog open={!!confirmState?.open} onClose={() => settle(false)} maxWidth="xs" fullWidth>
          <DialogTitle>{confirmState?.title}</DialogTitle>
          <DialogContent>
            <DialogContentText sx={{ whiteSpace: 'pre-line' }}>{confirmState?.content}</DialogContentText>
          </DialogContent>
          <DialogActions>
            <Button onClick={() => settle(false)}>取消</Button>
            <Button autoFocus variant="contained" color={confirmState?.danger ? 'error' : 'primary'}
              onClick={() => settle(true)}>
              {confirmState?.confirmText}
            </Button>
          </DialogActions>
        </Dialog>
      </ConfirmCtx.Provider>
    </ToastCtx.Provider>
  );
}
