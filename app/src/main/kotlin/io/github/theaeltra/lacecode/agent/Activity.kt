package io.github.theaeltra.lacecode.agent

/** What an agent is doing while its turn runs. */
internal enum class Activity { Thinking, Writing, Reading, Searching, Editing, Running, Fetching, Working }

/** Read from the newest [items] of a conversation. A tool that runs says more than text that has arrived. */
internal fun activityOf(items: List<AgentItem>): Activity {
    val turn = items.takeLastWhile { it !is UserMessage }
    val tool = turn.lastOrNull { it is ToolCall && it.status == ToolStatus.Running } as? ToolCall
    if (tool == null) {
        val last = turn.lastOrNull() as? AgentText
        return if (last != null && !last.isThought) Activity.Writing else Activity.Thinking
    }
    return when (tool.kind) {
        ToolKind.Read -> Activity.Reading
        ToolKind.Search -> Activity.Searching
        ToolKind.Edit, ToolKind.Delete, ToolKind.Move -> Activity.Editing
        ToolKind.Execute -> Activity.Running
        ToolKind.Fetch -> Activity.Fetching
        ToolKind.Think -> Activity.Thinking
        ToolKind.Mode, ToolKind.Other -> Activity.Working
    }
}
