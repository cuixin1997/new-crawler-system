// Shared with MCP and the crawler-script skill; edit shared/script-sdk.json.
import catalog from '../../../../shared/script-sdk.json' with { type: 'json' };

export const COMMAND_GROUPS = catalog.groups;
export const COMMANDS = catalog.commands;
const groupOf = (id) => COMMAND_GROUPS.find((group) => group.id === id);

export const commandsFor = (group) => COMMANDS.filter((command) => command.group === group);
export const parameterKindLabel = (parameter) => ({ positional_only: '仅位置参数',
  positional_or_keyword: '位置或关键字参数', keyword_only: '仅关键字参数' }[parameter.kind] || '');
export function commandMarkdown(command) {
  const parameters = command.parameters.map((parameter) => `- \`${parameter.label}\`（${parameterKindLabel(parameter)}）：${parameter.description}`).join('\n');
  const fields = Object.entries(command.returnFields || {}).map(([name, description]) => `- \`${name}\`：${description}`).join('\n');
  return `\`\`\`python\n${command.signature}\n\`\`\`\n${command.description}\n\n${parameters}\n\n返回：${command.returns}${fields ? `\n${fields}` : ''}\n\n${groupOf(command.group).capability}${command.notes ? `\n\n${command.notes}` : ''}`;
}
