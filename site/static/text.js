// Everything the site says, in English and French.
//
// Markup inside lines:
//   [[help]]            clickable command (runs "help")
//   [[aide]]       clickable command "help", shown as "aide"
//   <<https://...|txt>> external link
//   ~~text~~            struck through
//   **text**            highlighted

export const EMAIL = "contact@johanbaskovec.fr";

export const TEXT = {
  en: {
    welcome: "Welcome! I am Johan, a software engineer. If you have any question or need help, please send me a ~~ticket~~ e-mail.",
    firstLogin: "This is your first login. Make yourself at home.",
    commandsTitle: "Available commands:",
    commands: {
      help: "show this list",
      resume: "my resume",
      contact: "e-mail and contact form",
      change_language: "passer en français",
      projects: "(SOON)",
    },
    hint: "Type a command, or click on it. Tab completes, Up/Down browse the history.",
    notFound: (cmd) => `bash: ${cmd}: command not found`,
    didYouMean: (cmd) => `Did you mean [[${cmd}]]?`,
    tryHelp: "Type [[help]] to see the available commands.",
    languageSet: "Language: English. Type [[help]] to see the commands.",

    resume: [
      "**JOHAN BASKOVEC** - Software engineer",
      "",
      "== Experience ======================================",
      "  [to be completed]",
      "",
      "== Skills ==========================================",
      "  [to be completed]",
      "",
      "== Education =======================================",
      "  [to be completed]",
      "",
      "Want to work together? Type [[contact]].",
    ],

    contactIntro: (email) => [`E-mail: <<mailto:${email}|${email}>>`, "", "Or write to me right here:"],
    form: {
      title: "--- contact form ",
      name: "name",
      email: "e-mail",
      message: "message",
      send: "send",
      cancel: "cancel",
      help: "Enter: next field. Ctrl+Enter: send. Esc: cancel.",
      errors: {
        name: "error: please enter your name",
        email: "error: please enter a valid e-mail address, so I can answer",
        message: "error: the message is empty",
      },
      sending: "Sending message",
      sent: "[ OK ] Message sent. Thank you! I'll get back to you soon.",
      failed: (why) => `[FAIL] The message could not be sent: ${why}`,
      offline: "you seem to be offline",
      tooMany: "too many messages, please try again later",
      cancelled: "Cancelled.",
      retry: "You can try again with [[contact]], or write to the address above.",
    },

    projects: [
      "Loading projects...",
      "[#########...........] 45%",
      "",
      "Coming soon! (SOON)",
    ],

    // Hidden commands (not in the list, for the curious).
    whoami: "user (a very welcome guest)",
    sudo: "user is not in the sudoers file. This incident will be reported.",
    rmrf: "Nice try. ;-)",
    editor: (name) => `${name}: a fine choice, but this terminal only has [[contact]] to write things.`,
    hello: "Hello! Type [[help]] to see what I can do.",
    logout: ["logout", "Connection to johanbaskovec.fr closed."],
    reconnect: "[[reconnect|> reconnect]]",
    ls: "[[resume|resume.txt]]  [[contact|contact.txt]]  [[projects|projects/]]",
    history: "history",
  },

  fr: {
    welcome: "Bienvenue ! Je suis Johan, ingénieur logiciel. Si vous avez une question ou besoin d'aide, envoyez-moi un ~~ticket~~ e-mail.",
    firstLogin: "C'est votre première connexion. Faites comme chez vous.",
    commandsTitle: "Commandes disponibles :",
    commands: {
      help: "afficher cette liste",
      resume: "mon CV",
      contact: "e-mail et formulaire de contact",
      change_language: "switch to English",
      projects: "(BIENTÔT)",
    },
    hint: "Tapez une commande, ou cliquez dessus. Tab complète, Haut/Bas parcourent l'historique.",
    notFound: (cmd) => `bash: ${cmd} : commande introuvable`,
    didYouMean: (cmd) => `Vouliez-vous dire [[${cmd}]] ?`,
    tryHelp: "Tapez [[aide]] pour voir les commandes disponibles.",
    languageSet: "Langue : français. Tapez [[aide]] pour voir les commandes.",

    resume: [
      "**JOHAN BASKOVEC** - Ingénieur logiciel",
      "",
      "== Expérience ======================================",
      "  [à compléter]",
      "",
      "== Compétences =====================================",
      "  [à compléter]",
      "",
      "== Formation =======================================",
      "  [à compléter]",
      "",
      "Envie de travailler ensemble ? Tapez [[contact]].",
    ],

    contactIntro: (email) => [`E-mail : <<mailto:${email}|${email}>>`, "", "Ou écrivez-moi directement ici :"],
    form: {
      title: "--- formulaire de contact ",
      name: "nom",
      email: "e-mail",
      message: "message",
      send: "envoyer",
      cancel: "annuler",
      help: "Entrée : champ suivant. Ctrl+Entrée : envoyer. Échap : annuler.",
      errors: {
        name: "erreur : indiquez votre nom",
        email: "erreur : indiquez une adresse e-mail valide, pour que je puisse répondre",
        message: "erreur : le message est vide",
      },
      sending: "Envoi du message",
      sent: "[ OK ] Message envoyé. Merci ! Je vous réponds bientôt.",
      failed: (why) => `[ÉCHEC] Le message n'a pas pu être envoyé : ${why}`,
      offline: "vous semblez être hors ligne",
      tooMany: "trop de messages, réessayez plus tard",
      cancelled: "Annulé.",
      retry: "Vous pouvez réessayer avec [[contact]], ou écrire à l'adresse ci-dessus.",
    },

    projects: [
      "Chargement des projets...",
      "[#########...........] 45%",
      "",
      "Bientôt disponible ! (SOON)",
    ],

    whoami: "user (un invité très bienvenu)",
    sudo: "user n'appartient pas au fichier sudoers. Cet incident sera signalé.",
    rmrf: "Bien essayé. ;-)",
    editor: (name) => `${name} : excellent choix, mais ce terminal n'a que [[contact]] pour écrire.`,
    hello: "Bonjour ! Tapez [[aide]] pour voir ce que je sais faire.",
    logout: ["déconnexion", "Connection to johanbaskovec.fr closed."],
    reconnect: "[[reconnect|> se reconnecter]]",
    ls: "[[cv|cv.txt]]  [[contact|contact.txt]]  [[projets|projets/]]",
    history: "historique",
  },
};
