import { Box, Card, CardContent, Typography } from '@mui/material';
import { alpha } from '@mui/material/styles';

/** 统计卡片（概览/数据页共用）：图标 + 大数字 + 标签；color 走主题色名，传 onClick 时整卡可点并带悬浮反馈 */
export default function StatCard({ icon, label, value, color = 'primary', onClick }) {
  return (
    <Card
      sx={{
        flex: '1 1 200px', minWidth: 200,
        cursor: onClick ? 'pointer' : 'default',
        transition: 'border-color 150ms ease',
        '&:hover': onClick ? { borderColor: 'primary.main' } : {},
      }}
      onClick={onClick}
    >
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2, py: 2 }}>
        <Box sx={{ color: `${color}.main`, bgcolor: (theme) => alpha(theme.palette[color].main, 0.07), width: 40, height: 40,
          display: 'grid', placeItems: 'center', borderRadius: 1 }}>{icon}</Box>
        <Box>
          <Typography variant="h5" sx={{ fontWeight: 600, fontVariantNumeric: 'tabular-nums' }}>{value == null ? '–' : value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}
