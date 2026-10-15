import { Box, Card, CardContent, Typography } from '@mui/material';

/** 统计卡片（概览/数据页共用）：图标 + 大数字 + 标签；color 走主题色名，传 onClick 时整卡可点并带悬浮反馈 */
export default function StatCard({ icon, label, value, color = 'primary', onClick }) {
  return (
    <Card
      sx={{
        flex: '1 1 200px', minWidth: 200,
        cursor: onClick ? 'pointer' : 'default',
        '&:hover': onClick ? { boxShadow: 4 } : {},
      }}
      onClick={onClick}
    >
      <CardContent sx={{ display: 'flex', alignItems: 'center', gap: 2, py: 2 }}>
        <Box sx={{ color: `${color}.main` }}>{icon}</Box>
        <Box>
          <Typography variant="h5" sx={{ fontWeight: 700 }}>{value == null ? '–' : value}</Typography>
          <Typography variant="body2" color="text.secondary">{label}</Typography>
        </Box>
      </CardContent>
    </Card>
  );
}
