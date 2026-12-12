package com.example.meowmba.core.agent

/** Grounded product instructions, independent of model size, network and tool permissions. */
object AppGuide {
    enum class Topic { MODELS, APPEARANCE, CONNECTIONS, PERSONALITY, FLOW, CAPABILITIES, RING, VOICE, FILES, APPS, PRIVACY, WEATHER, NAVIGATION, NOTES, DESK, WORKFLOWS, PROJECTS, MEDIA, ROBOTS, BRAIN, BROWSER }
    data class Step(val title: String, val message: String, val actions: List<String>)
    val sequence = listOf(Topic.MODELS, Topic.APPEARANCE, Topic.CONNECTIONS, Topic.PERSONALITY, Topic.FLOW)
    fun stage(value: String?): Int = value?.toIntOrNull()?.coerceIn(0, sequence.size) ?: 0
    fun content(topic: Topic) = when (topic) {
        Topic.MODELS -> Step("Choose your AI", "Would you like to keep the included offline AI, download a stronger local model, use OpenRouter's free router, or enter your own API key?\n\nIncluded AI works without an account. A larger local model stays on your phone but needs a download, storage and enough memory; speed varies by phone. OpenRouter's free router needs an account, an API key and internet, with availability and usage limits. Your own provider key uses that provider's models, privacy terms and possible charges.\n\nYou can configure all three options and switch in AI & models. Cloud chat sends messages to the selected provider only after you opt in; it does not enable remote automation.", listOf("Use included AI", "Download local model", "AI & models"))
        Topic.APPEARANCE -> Step("Make Meow yours", "Next, choose the avatar and background you like. Avatar settings has styles, animal forms, colors and size. Background settings has scenes and animations. These choices are reversible.\n\nFlow is your usual home. Swipe right from Flow or choose Show avatar to see Meow; a supported dock can also open avatar mode.", listOf("Avatar", "Background", "Show avatar"))
        Topic.CONNECTIONS -> Step("Set up Connections", "Connections shows what this edition can connect to. Start with a connection you actually use; Meow will open its setup, and Android will ask for any needed permission. You can skip everything and keep offline chat.\n\nIn the Play edition, cloud chat is optional in AI & models. Desktop/server automation, external MCP, Meta glasses, Spotify/home adapters and the SR16 adapter are unavailable. A saved key cannot enable those adapters.", listOf("Connections", "Smart ring", "Privacy"))
        Topic.PERSONALITY -> Step("Get to know Meow", "Would you like to get to know your avatar? You can give Meow a name and choose a playful appearance. Ask me to write a story, brainstorm hobby ideas, or explain something. I'm a digital companion; my expressions are animations, and I don't have a human life or personal experiences.\n\nYou can share a hobby if you'd like. Ask to remember it, then review or delete it in Memory. Sharing is optional. Your name, appearance and memory controls are in Settings and Memory.", listOf("Settings", "Memory", "Chat"))
        Topic.FLOW -> Step("Give Flow something to watch", "Open Flow and use Tell Meow to add a thought, note or follow-up. For example: “Keep an eye on my garden project” or “Remind me to check my packing list.” Choose the visible Keep in mind action to save it. Review the resulting item and available actions before relying on a reminder.\n\nFresh updates appear at the top. Tap one to see recent updates and items needing attention; new does not always mean urgent. Connections and Android permissions determine which outside signals Flow can receive. Ask “How do I use Flow?” any time.", listOf("Flow", "Chat", "Connections"))
        Topic.CAPABILITIES -> Step("What can Meow do?", "With the included AI, I can chat briefly, explain app features and open their setup screens using this guide. Try “How do I change my background?”, “Help me choose an AI”, “How do I connect my ring?” or “How do I add something to Flow?”\n\nYou can use Flow, notes, files, appearance, local model downloads and supported R08 mouse controls. Ask me to draft a note or brainstorm ideas. Basic chat cannot execute general tool tasks or live lookups. A compatible stronger local model can use supported local tools; permissions and confirmations still apply. Play-disabled integrations remain unavailable regardless of your model.", listOf("AI & models", "Flow", "Settings"))
        Topic.RING -> Step("Use your ring", "Open Smart ring, connect a supported R08 and enable its Android ring-control accessibility permission when asked. The ring settings explain taps, swipes, cursor movement, sleep and scroll distance. Test the signals before using other apps.\n\nThe Play edition includes R08 controls. SR16 LED notifications, sensors and media are excluded from this edition; changing permissions cannot restore that adapter.", listOf("Smart ring", "Connections"))
        Topic.VOICE -> Step("Talk to Meow", "Start in Settings to enable the microphone and choose voice and wake-word options. Android must grant microphone access. AI & models → Device speech & offline voices manages speech downloads. A wake word starts listening; the selected chat AI then answers. You can keep everything on-device.\n\nTry a quiet room and a short phrase. If recognition fails, type your message in Chat. You can turn the mic off anytime.", listOf("Settings", "AI & models", "Chat"))
        Topic.FILES -> Step("Work with files", "Open Files to browse app-accessible documents and downloads. Android's picker controls access to other folders. Choose a file and use the actions shown for that file. Basic chat can explain the steps but cannot silently change files or grant Android permissions.", listOf("Files", "Chat"))
        Topic.APPS -> Step("Manage apps", "Swipe up to open the app drawer. Tap an app to launch it. Touch and hold an app for favorites, folders, App info and Uninstall. Android asks you to confirm removal; some system apps can only be managed or disabled in App info.", listOf("Apps"))
        Topic.WEATHER -> Step("Check the weather", "Open Weather and use the location and refresh controls shown there. Foreground location permission helps find nearby weather; network access is needed for current conditions. If no data is available, check connection and location settings. Basic chat can guide you through this page without pretending to have fetched the weather.", listOf("Weather", "Privacy"))
        Topic.NAVIGATION -> Step("Use driving and navigation", "Open Auto to see navigation and driving settings. Configure location and only the driving inputs you want to use. Follow the page's actual connection and permission prompts; background location is excluded from Play. Set things up while parked. Availability of vehicle/OBD data depends on compatible connected hardware.", listOf("Auto", "Privacy"))
        Topic.NOTES -> Step("Keep notes", "Open Notes for the local vault and note controls. Use the visible create, open and edit actions, and check the saved result. Files can help you find exports. For a fact you want Meow to remember, say “remember that …”, then review it in Memory. Saving can be paused in Memory; Meow reports unavailable storage instead of claiming it saved.", listOf("Notes", "Memory", "Files"))
        Topic.DESK -> Step("Explore Meow's Desk", "Open Desk to explore the illustrated workspace, drawers and shortcuts. Choose a shortcut to open its real feature page. Flow remains the default when you return Home unless you explicitly opened avatar mode or an enabled dock is active.", listOf("Desk", "Flow", "Show avatar"))
        Topic.WORKFLOWS -> Step("Use local workflows", "Open Agents to review available workflow starters, forms and saved work. Choose a starter, fill in its inputs and review the proposed actions and saved results. Basic AI can explain the app; general planning needs a compatible stronger local model. External MCP and remote service actions remain blocked in Play.", listOf("Agents", "AI & models", "Files"))
        Topic.PROJECTS -> Step("Organize a project", "Open Projects to review project information and work. Use the page's visible create/edit controls and check its saved state. Basic chat can help draft ideas; advanced project planning needs a supported configured model. A project description does not grant permission to execute external tools or publish anything.", listOf("Projects", "AI & models", "Files"))
        Topic.MEDIA -> Step("Make or manage media", "Open Vending for Studio's media choices and results. Choose an available local action and review its model/download requirements and actual output. Basic chat can help draft a prompt but cannot generate media itself. Remote image, music, audio and video generation adapters remain blocked in Play; camera OCR and labels are separate on-device features.", listOf("Vending", "AI & models", "Files"))
        Topic.ROBOTS -> Step("Connect a robot", "Open Robot for LOOI status, pairing, emotion previews and the Disable control/Disconnect buttons, or Cozmo for its separate connection page. Check the actual connection status before using any hardware control. Avatar previews are not proof the robot moved. Compatible hardware and its required connection are necessary; an unavailable external bridge cannot be enabled by an AI choice.", listOf("Robot", "Cozmo", "Connections"))
        Topic.BRAIN -> Step("Understand the avatar brain", "Open Brain to inspect the avatar's local neural status and controls. This is separate from the chat AI in AI & models. Use the visible local options and diagnostics; the remote neural/server backend remains disabled in Play. An animated expression is not evidence of a physical sensor reading or robot movement.", listOf("Brain", "AI & models"))
        Topic.BROWSER -> Step("Browse the web", "Open Browser and enter a web address using its visible controls. Internet access is needed for online pages. You control website sign-ins and actions. The Play edition excludes the autonomous Accessibility phone agent; ordinary browsing does not enable it. Basic chat can explain steps without claiming it operated a website.", listOf("Browser", "Privacy"))
        Topic.PRIVACY -> Step("Control privacy", "Privacy and Settings let you review microphone, camera and data controls. Memory lets you review remembered information. Permissions and cloud chat are optional; the included AI works without an account. You choose which provider receives chat when you enable cloud AI.", listOf("Privacy", "Memory", "Settings"))
    }
    /** Exact navigation requests only; prose and arbitrary tool commands never become actions. */
    fun requestedAction(raw: String): String? {
        val text = raw.lowercase().trim().trimEnd('.', '!', '?')
        if (text in setOf("download a better local model", "download a local model", "download a better model")) return "Download local model"
        if (text in setOf("use free openrouter", "use openrouter", "use my api key", "enter my api key")) return "AI & models"
        val target = Regex("^(?:open|show|take me to) (?:the )?(.+?)(?: please)?$").matchEntire(text)?.groupValues?.get(1) ?: return null
        return when (target) {
            "ai and models", "ai & models", "model settings", "ai models" -> "AI & models"
            "connections", "connection settings" -> "Connections"
            "avatar", "avatar mode" -> "Show avatar"
            "avatar settings" -> "Avatar"
            "backgrounds", "background settings" -> "Background"
            "flow" -> "Flow"
            "chat" -> "Chat"
            "settings" -> "Settings"
            "privacy", "privacy settings" -> "Privacy"
            "memory" -> "Memory"
            "files" -> "Files"
            "app drawer", "apps" -> "Apps"
            "ring settings", "smart ring" -> "Smart ring"
            "weather" -> "Weather"
            "navigation", "auto" -> "Auto"
            "notes", "vault" -> "Notes"
            "desk" -> "Desk"
            "agents", "workflows" -> "Agents"
            "projects" -> "Projects"
            "studio", "vending" -> "Vending"
            "robot", "looi" -> "Robot"
            "cozmo" -> "Cozmo"
            "brain" -> "Brain"
            "browser" -> "Browser"
            else -> null
        }
    }
    fun match(raw: String, current: Topic? = null): Topic? {
        val text = raw.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (text in setOf("what does that mean", "explain those options", "what are the options", "help me set it up", "all three", "all 3", "what does local mean")) return current ?: Topic.MODELS
        if (listOf("what can you do", "what can meow do", "how do i use this app", "help me use meow", "show me what you can do").any(text::contains)) return Topic.CAPABILITIES
        val help = Regex("\\b(how|help|explain|show me|set up|setup|open|change|choose|download|use|connect)\\b").containsMatchIn(text)
        if (!help) return null
        return when {
            listOf("model", "openrouter", "api key", "local ai", "better ai").any(text::contains) -> Topic.MODELS
            listOf("background", "avatar", "animation", "appearance").any(text::contains) -> Topic.APPEARANCE
            text.contains("flow") || text.contains("calendar") || text.contains("notification") -> Topic.FLOW
            text.contains("weather") -> Topic.WEATHER
            listOf("navigation", "driving", "car mode", "obd").any(text::contains) -> Topic.NAVIGATION
            listOf("notes", "vault").any(text::contains) -> Topic.NOTES
            text.contains("desk") -> Topic.DESK
            listOf("workflow", "agents", "business").any(text::contains) -> Topic.WORKFLOWS
            text.contains("project") -> Topic.PROJECTS
            listOf("studio", "vending", "media", "generate image", "generate video", "generate music").any(text::contains) -> Topic.MEDIA
            listOf("robot", "looi", "cozmo").any(text::contains) -> Topic.ROBOTS
            listOf("brain", "neural").any(text::contains) -> Topic.BRAIN
            text.contains("browser") -> Topic.BROWSER
            text.contains("ring") -> Topic.RING
            listOf("voice", "wake word", "microphone", "speech").any(text::contains) -> Topic.VOICE
            listOf("connection", "spotify", "mcp", "desktop", "glasses", "server").any(text::contains) -> Topic.CONNECTIONS
            listOf("file", "document").any(text::contains) -> Topic.FILES
            listOf("uninstall", "app drawer").any(text::contains) -> Topic.APPS
            listOf("privacy", "permission", "memory").any(text::contains) -> Topic.PRIVACY
            listOf("your name", "hobbies", "know you").any(text::contains) -> Topic.PERSONALITY
            else -> if (text.startsWith("how do i ") || text.startsWith("help me use ")) Topic.CAPABILITIES else null
        }
    }
}
