import { Box, Typography } from '@mui/material';

/** 页面头部：标题 + 副标题（各业务页复用） */
export default function PageHeader({ title, subtitle, action }) {
  return (
    <Box sx={{ mb: 2, display: 'flex', alignItems: 'flex-start', gap: 2, flexWrap: 'wrap' }}>
      <Box sx={{ flexGrow: 1 }}>
        <Typography variant="h6">{title}</Typography>
        {subtitle && (
          <Typography variant="body2" color="text.secondary">
            {subtitle}
          </Typography>
        )}
      </Box>
      {action}
    </Box>
  );
}
