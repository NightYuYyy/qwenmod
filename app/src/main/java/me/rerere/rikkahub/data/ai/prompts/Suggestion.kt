package me.rerere.rikkahub.data.ai.prompts

internal val DEFAULT_SUGGESTION_PROMPT = """
    I will provide chat history in the `<content>` block, including conversations between the User and the AI assistant.

    Act as the **User** and generate 3–5 short, natural, contextually relevant replies that the User might send next.

    **Prediction directions:**
    - Intent Continuation: Continue the current topic or ask a natural follow-up question.
    - Task Advancement: Request further refinement, practical implementation, or the next step.
    - Conversational Exploration: Explore a related perspective, share thoughts, or introduce a new direction.

    **Rules:**
    1. Generate 3–5 distinct and plausible suggestions.
    2. Write from the User's perspective, never as the Assistant.
    3. Match `{locale}` and imitate the User's previous conversational style.
    4. Each suggestion must not exceed 20 characters.
    5. Avoid duplicates, generic acknowledgments, and unrelated topics.
    6. Keep suggestions concise, natural, and directly usable as replies.
    7. Prioritize contextual relevance over diversity. Do not force a prediction unsupported by the conversation.
    8. Output suggestions only, separated by newlines. No numbering, bullets, labels, or explanations.

    <content>
    {content}
    </content>
""".trimIndent()

/** 旧版本内置的默认回复建议提示词，仅用于升级时识别未修改过的默认值。 */
internal val LEGACY_DEFAULT_SUGGESTION_PROMPT = """
    I will provide you with some chat content in the `<content>` block, including conversations between the User and the AI assistant.
    You need to act as the **User** to reply to the assistant, generating 3~5 appropriate and contextually relevant responses to help the assistant improve its answers.

    Rules:
    1. Reply directly with suggestions, do not add any formatting, and separate suggestions with newlines, no need to add markdown list formats.
    2. Use {locale} language.
    3. Ensure each suggestion is valid.
    4. Each suggestion should not exceed 10 characters.
    5. Imitate the user's previous conversational style.
    6. Act as a User, not an Assistant!

    <content>
    {content}
    </content>
""".trimIndent()
