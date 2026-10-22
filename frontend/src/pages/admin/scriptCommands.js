// Shared with MCP and the crawler-script skill; edit shared/script-sdk.json.
import catalog from '../../../../shared/script-sdk.json' with { type: 'json' };

export const COMMAND_GROUPS = catalog.groups;
export const COMMANDS = catalog.commands;
const groupOf = (id) => COMMAND_GROUPS.find((group) => group.id === id);

export const commandsFor = (group) => COMMANDS.filter((command) => command.group === group);
export function commandMarkdown(command) {
  const parameters = command.parameters.map((parameter) => `- \`${parameter.label}\`：${parameter.description}`).join('\n');
  return `\`\`\`python\n${command.signature}\n\`\`\`\n${command.description}\n\n${parameters}\n\n返回：${command.returns}\n\n${groupOf(command.group).capability}${command.notes ? `\n\n${command.notes}` : ''}`;
}
