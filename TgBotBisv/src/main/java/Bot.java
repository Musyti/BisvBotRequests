import org.telegram.telegrambots.bots.TelegramLongPollingBot;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.Chat;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


public class Bot extends TelegramLongPollingBot {

    private static final String DB_URL = "jdbc:sqlite:provider_bot.db";
    private static final long ADMIN_CHAT_ID = 1L;
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM HH:mm");

    // Состояния пользователей
    private enum State {
        NONE, REGISTER_PHONE, REGISTER_NAME, REGISTER_ROLE,
        NEW_REQUEST_PHONE, NEW_REQUEST_NAME, NEW_REQUEST_ADDRESS,
        NEW_REQUEST_TYPE, NEW_REQUEST_TARIFF, NEW_REQUEST_ORG, EDIT_REQUEST_ADDRESS, NEW_REQUEST_COMMENT,
        EDIT_USER_NAME, EDIT_USER_PHONE, EDIT_INSTALLER_TYPES
    }

    private final Map<Long, State> userStates = new HashMap<>();
    private final Map<Long, String> tempData = new HashMap<>();

    public Bot() {
        initDatabase();
        initTestInstallers();

        // ✅ ДНЕВНОЙ СБРОС ЛИМИТОВ (каждый день в 00:00)
        new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(60000); // проверка каждую минуту
                    LocalDateTime now = LocalDateTime.now();
                    if (now.getHour() == 0 && now.getMinute() == 0) {
                        resetDailyInstallerLimits();
                        System.out.println("✅ Дневные лимиты монтажников сброшены");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }).start();
    }

    @Override
    public String getBotUsername() {
        return "@bisv_requests_bot";
    }

    @Override
    public String getBotToken() {
        return "8252623095:AAHbRViDgdk64QJoP4ShJ1BBNVxrxwdXOzc"; // Замените на ваш токен
    }

    @Override
    public void onUpdateReceived(Update update) {
        long chatId = getChatId(update);

        // ✅ 1. CALLBACK ПЕРВЫМ с return!
        if (update.hasCallbackQuery()) {
            handleCallbackQuery(chatId, update.getCallbackQuery().getData());
            return;  // ✅ ВЫХОД!
        }

        // ✅ 2. МЕССАДЖИ
        if (update.hasMessage() && update.getMessage().hasText()) {
            String text = update.getMessage().getText();
            State state = userStates.getOrDefault(chatId, State.NONE);

            if (state != State.NONE) {
                handleUserState(chatId, text, state);
                return;  // ✅ ВЫХОД!
            }

            // ✅ 3. Только команды - БД запрос
            String role = getUserRole(chatId);
            handleCommand(chatId, text, role);
            return;
        }
    }

    private long getChatId(Update update) {
        if (update.hasMessage()) return update.getMessage().getChatId();
        if (update.hasCallbackQuery()) return update.getCallbackQuery().getMessage().getChatId();
        return 0;
    }

    // ====== БАЗА ДАННЫХ ======
    private void initDatabase() {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             Statement stmt = conn.createStatement()) {

            // 1. Таблица пользователей
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                telegram_id INTEGER UNIQUE,
                role VARCHAR(20) NOT NULL CHECK(role IN ('client','operator','installer')),
                name VARCHAR(256) NOT NULL,
                phone VARCHAR(20) NOT NULL
            )""");

            // 2. Таблица клиентов
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS clients (
                user_id INTEGER PRIMARY KEY,
                client_type VARCHAR(20) DEFAULT 'individual',
                organization TEXT,
                FOREIGN KEY(user_id) REFERENCES users(id)
            )""");

            // 3. Типы заявок
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS request_types (
                id INTEGER PRIMARY KEY,
                name VARCHAR(100) NOT NULL
            )""");

            // 4. Статусы заявок
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS request_statuses (
                id INTEGER PRIMARY KEY,
                name VARCHAR(100) NOT NULL
            )""");

            // 5. Тарифы
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS tariffs (
                id INTEGER PRIMARY KEY,
                name VARCHAR(100) NOT NULL,
                price INTEGER NOT NULL,
                type VARCHAR(20) NOT NULL
            )""");

            // 6. Монтажники
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS installers (
                user_id INTEGER PRIMARY KEY,
                request_type_id INTEGER NOT NULL,
                telegram_tag VARCHAR(50),
                FOREIGN KEY(user_id) REFERENCES users(id),
                FOREIGN KEY(request_type_id) REFERENCES request_types(id)
            )""");

            // 7. Заявки
            stmt.execute("""
            CREATE TABLE IF NOT EXISTS requests (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                client_id INTEGER NOT NULL,
                tariff_id INTEGER NOT NULL,
                type_id INTEGER NOT NULL,
                status_id INTEGER NOT NULL,
                address VARCHAR(256) NOT NULL,
                phone VARCHAR(20),
                client_name VARCHAR(256),
                organization VARCHAR(256),
                comment TEXT,
                installer_id INTEGER,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                daily_counted TINYINT DEFAULT 1,  -- ✅ НОВОЕ ПОЛЕ
                FOREIGN KEY(client_id) REFERENCES clients(user_id),
                FOREIGN KEY(tariff_id) REFERENCES tariffs(id),
                FOREIGN KEY(type_id) REFERENCES request_types(id),
                FOREIGN KEY(status_id) REFERENCES request_statuses(id),
                FOREIGN KEY(installer_id) REFERENCES users(id)
            )
            """);

            // ✅ МИГРАЦИЯ: для существующих БД добавить колонку
            try {
                stmt.execute("ALTER TABLE requests ADD COLUMN daily_counted TINYINT DEFAULT 1");
                System.out.println("✅ Колонка daily_counted добавлена");
            } catch (SQLException e) {
                // Колонка уже существует - нормально
                System.out.println("Колонка daily_counted уже есть");
            }

            // Заполнение справочников
            stmt.execute("DELETE FROM request_types");
            stmt.execute("INSERT INTO request_types VALUES (1,'Частный дом'), (2,'Квартира'), (3,'Организация')");
            stmt.execute("UPDATE requests SET daily_counted = 1 WHERE daily_counted IS NULL");
            stmt.execute("DELETE FROM request_statuses");
            stmt.execute("INSERT INTO request_statuses VALUES (1,'new'), (2,'moderated'), (3,'assigned'), (4,'completed')");


            stmt.execute("DELETE FROM tariffs");
            // ❌ УДАЛИ старые тарифы
// stmt.execute("INSERT INTO tariffs VALUES ...");

// ✅ НОВЫЕ ТАРИФЫ по типам заявки
            stmt.execute("DELETE FROM tariffs");
            stmt.execute("INSERT INTO tariffs VALUES " +
                    "(1,'Серебряный (500 руб./мес., 100 Мбит/с.)',500,'home'), " +           // Частный дом 1
                    "(2,'Золотой (1000 руб./мес., 300 Мбит/с.)',1000,'home'), " +             // Частный дом 2
                    "(3,'Платиновый (1500 руб./мес., 500 Мбит/с.)',1500,'home'), " +          // Частный дом 3

                    "(4,'Домашний за 199 (199 руб./мес., 20 Мбит/с.)',199,'apartment'), " +   // Квартира 1
                    "(5,'Домашний за 350 (350 руб./мес., 40 Мбит/с.)',350,'apartment'), " +   // Квартира 2
                    "(6,'Домашний за 450 (450 руб./мес., 70 Мбит/с.)',450,'apartment'), " +   // Квартира 3
                    "(7,'Домашний за 550 (550 руб./мес., 100 Мбит/с.)',550,'apartment'), " +  // Квартира 4
                    "(8,'Домашний за 750 (750 руб./мес., 300 Мбит/с.)',750,'apartment'), " +  // Квартира 5
                    "(9,'Имба (1500 руб./мес., 1000 Мбит/с.)',1500,'apartment'), " +          // Квартира 6

                    "(10,'Малый бизнес 10 (1100 руб./мес, 10 Мбит/с)',1100,'org'), " +        // Организация 1
                    "(11,'Малый бизнес 20 (2200 руб./мес, 20 Мбит/с)',2200,'org'), " +        // Организация 2
                    "(12,'Малый бизнес 50 (5000 руб./мес, 50 Мбит/с)',5000,'org'), " +        // Организация 3
                    "(13,'Малый бизнес 70 (9900 руб./мес, 70 Мбит/с)',9900,'org')");          // Организация 4


            System.out.println("✅ База данных инициализирована");
            try {
                PreparedStatement psAdmin = conn.prepareStatement(
                        "INSERT OR IGNORE INTO users (telegram_id, role, name, phone) VALUES (?, 'admin', 'Администратор', '+70000000000')");
                psAdmin.setLong(1, ADMIN_CHAT_ID);
                psAdmin.executeUpdate();
                System.out.println("✅ Админ зарегистрирован: " + ADMIN_CHAT_ID);
            } catch (SQLException e) {
                System.out.println("Админ уже существует");
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        // В конец initDatabase(), перед закрытием соединения:


    }

    private void initTestInstallers() {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             Statement stmt = conn.createStatement()) {

            // Очистить старые тестовые данные
            stmt.execute("DELETE FROM installers WHERE user_id NOT IN (SELECT id FROM users)");

            // Петров Петр (все типы)
            stmt.execute("""
            INSERT OR IGNORE INTO users (telegram_id, role, name, phone) 
            VALUES (999999999, 'installer', 'Петров Петр', '+79991234567')
            """);
            stmt.execute("""
            INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) 
            SELECT id, 1, '@petrov_install' FROM users WHERE telegram_id = 999999999
            """);
            stmt.execute("""
            INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) 
            SELECT id, 2, '@petrov_install' FROM users WHERE telegram_id = 999999999
            """);
            stmt.execute("""
            INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) 
            SELECT id, 3, '@petrov_install' FROM users WHERE telegram_id = 999999999
            """);

            // Иванов Иван (только квартиры)
            stmt.execute("""
            INSERT OR IGNORE INTO users (telegram_id, role, name, phone) 
            VALUES (888888888, 'installer', 'Иванов Иван', '+79997654321')
            """);
            stmt.execute("""
            INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) 
            SELECT id, 2, '@ivanov_install' FROM users WHERE telegram_id = 888888888
            """);

            System.out.println("✅ Тестовые монтажники созданы БЕЗ ОШИБОК");

        } catch (SQLException e) {
            System.out.println("Предупреждение: " + e.getMessage());
        }
    }



    // ====== ОБРАБОТКА КОМАНД ======
    private void handleCommand(long chatId, String text, String role) {
        switch (text) {
            case "/start" -> sendMainMenu(chatId, role);
            case "/register" -> startRegistration(chatId);
            case "/tag" -> {
                String[] parts = text.split(" ");
                if (parts.length != 2 || !parts[1].matches("\\d+")) {
                    sendText(chatId, "❌ Используй: /tag 123456789");
                    return;
                }

                long telegramId = Long.parseLong(parts[1]);
                getInstallerTag(chatId, telegramId);
            }
            case "/new_request" -> {
                if ("client".equals(role) && !canClientCreateRequest(chatId)) {
                    sendText(chatId, "❌ У вас уже 3 активные заявки!\n" +
                            "⏳ Дождитесь обработки или обратитесь к оператору");
                    return;
                }
                if (role != null && !role.equals("installer")) {
                    startNewRequest(chatId);
                } else {
                    sendText(chatId, "❌ Только для клиентов и операторов");
                }
            }


            case "/requests" -> {
                if ("admin".equals(role) || "operator".equals(role)) showOperatorRequests(chatId);
                else sendText(chatId, "❌ Только для операторов");
            }
            case "/my_requests" -> showMyRequests(chatId);
            case "/stats" -> {
                if ("admin".equals(role)) {
                    showStats(chatId);
                } else {
                    sendText(chatId, "❌ Только для Администраторов");
                }
            }
            case "/debug_installers" -> {
                try (Connection conn = DriverManager.getConnection(DB_URL);
                     PreparedStatement ps = conn.prepareStatement("""
             SELECT u.name, u.telegram_id, i.telegram_tag, i.request_type_id, rt.name 
             FROM users u JOIN installers i ON u.id=i.user_id 
             JOIN request_types rt ON i.request_type_id=rt.id""")) {

                    ResultSet rs = ps.executeQuery();
                    StringBuilder sb = new StringBuilder("🔧 Все монтажники:\n\n");
                    while (rs.next()) {
                        sb.append("👤 ").append(rs.getString("name"))
                                .append(" (").append(rs.getLong("telegram_id")).append(")")
                                .append(" @").append(rs.getString("telegram_tag"))
                                .append(" → ").append(rs.getString("name")).append("\n");
                    }
                    sendText(chatId, sb.toString());
                } catch (SQLException e) {
                    sendText(chatId, "Ошибка отладки");
                }
            }

            default -> {
                if (text.startsWith("/search ")) {
                    if ("admin".equals(role) || "operator".equals(role)) searchRequests(chatId, text.substring(7));
                } else if (text.startsWith("/request ")) {
                    if ("admin".equals(role) || "operator".equals(role) || "installer".equals(role)) {
                        showRequestDetails(chatId, text.substring(9));
                    }
                } else if (text.startsWith("/tag ")) {
                    String[] parts = text.split(" ");
                    if (parts.length != 2 || !parts[1].matches("\\d+")) {
                        sendText(chatId, "❌ `/tag 123456789`");
                        return;
                    }
                    long telegramId = Long.parseLong(parts[1]);
                    getUserTagFromTelegram(chatId, telegramId);
                }
                else {
                    sendText(chatId, "Неизвестная команда. /start");
                }
            }
        }
    }

    // ====== СОСТОЯНИЯ ======
    private void handleUserState(long chatId, String text, State state) {
        System.out.println("🔍 STATE: " + state + " text='" + text + "'");


        int userId = 0;
        String tempDataStr = tempData.get(chatId);
        if (tempDataStr != null && tempDataStr.contains("edit_user_id=")) {
            try {
                userId = Integer.parseInt(tempDataStr.split("edit_user_id=")[1].split(",")[0]);
            } catch (Exception e) {
                System.err.println("❌ userId parse error: " + e.getMessage());
            }
        }
        switch (state) {
            case EDIT_USER_NAME -> saveUserName(chatId,  userId, text);
            case EDIT_USER_PHONE -> saveUserPhone(chatId, userId, text);  // ✅ Добавили!
            case EDIT_INSTALLER_TYPES -> saveInstallerTypes(chatId, userId, text);
            // ✅ РЕГИСТРАЦИЯ (ВСЕ РОЛИ)
            case REGISTER_PHONE -> {
                tempData.put(chatId, "phone=" + text);
                userStates.put(chatId, State.REGISTER_NAME);
                sendText(chatId, "👤 ФИО (если организация - ИП или ООО):");
            }
            case REGISTER_NAME -> {
                tempData.put(chatId, tempData.get(chatId) + ",name=" + text);
                userStates.put(chatId, State.REGISTER_ROLE);
                sendInlineMenu(chatId, "🎭 Роль:", List.of("role_client"));
            }

            // ✅ КЛИЕНТ - упрощенная схема (type→tariff→address→comment)
            case NEW_REQUEST_ADDRESS -> {
                String role = getUserRole(chatId);
                String currentData = tempData.getOrDefault(chatId, "");
                tempData.put(chatId, currentData + ",address=" + text);
                    // Админ/оператор: address → TYPE (callback!)
                    sendInlineMenu(chatId, "🏠 Тип заявки:", List.of(
                            "type_home",      // Частный дом
                            "type_apartment", // Квартиры
                            "type_org"        // Организация
                    ));
                    userStates.put(chatId, State.NEW_REQUEST_TYPE);  // Для обработки callback
            }

            case NEW_REQUEST_COMMENT -> saveNewRequest(chatId);

            // ✅ АДМИН/ОПЕРАТОР - ПОЛНАЯ схема (phone→name→address→type→tariff→comment)
            case NEW_REQUEST_PHONE -> {
                System.out.println("🔍 PHONE: '" + text + "'");
                tempData.put(chatId, "phone=" + text.trim());
                System.out.println("📱 SAVED: " + tempData.get(chatId));

                userStates.put(chatId, State.NEW_REQUEST_NAME);
                System.out.println("✅ STATE → NEW_REQUEST_NAME");

                sendText(chatId, "👤 ФИО клиента (если организация - ИП или ООО):");
            }
            case NEW_REQUEST_NAME -> {
                System.out.println("🎯 NEW_REQUEST_NAME СРАБОТАЛ! text='" + text + "'");
                String currentData = tempData.get(chatId);
                System.out.println("📋 До: " + currentData);
                tempData.put(chatId, currentData + ",name=" + text.trim());
                System.out.println("📋 После: " + tempData.get(chatId));
                userStates.put(chatId, State.NEW_REQUEST_ADDRESS);
                sendText(chatId, "🏠 Адрес:");
                System.out.println("✅ Отправлен запрос адреса");
            }


            // Редактирование
            case EDIT_REQUEST_ADDRESS -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",address=[^,]*", ",address=" + text));
                sendInlineMenu(chatId, "✏️ Подтвердить:", List.of("edit_save", "edit_cancel"));
            }
        }
    }

    // ====== CALLBACK ======
    private void handleCallbackQuery(long chatId, String data) {
        System.out.println("DEBUG: Callback received: " + data + " from chat " + chatId);
        if ("limit_reached".equals(data)) {
            sendText(chatId, "⏳ Вы достигли лимита незавершенных заявок.\nЗавершите текущие перед новыми.");
            return;
        }
        if (data.startsWith("page_")) {
            int page = Integer.parseInt(data.substring(5));
            showOperatorRequests(chatId, page);
            return;
        }

        String[] parts = data.split("_");
        System.out.println("DEBUG: parts[0] = '" + parts[0] + "' (длина массива: " + parts.length + ")");

        switch (data) {
            case "role_client", "role_operator", "role_admin", "role_installer" -> {
                if (!"admin".equals(getUserRole(chatId))) {
                    sendText(chatId, "❌ Только администратор");
                    return;
                }

                String newRole = switch (data) {
                    case "role_client" -> "client";
                    case "role_operator" -> "operator";
                    case "role_admin" -> "admin";
                    case "role_installer" -> "installer";
                    default -> null;
                };


                // ✅ Извлекаем userId
                String tempDataStr = tempData.get(chatId);
                int userId = Integer.parseInt(tempDataStr.split("edit_user_id=")[1].split(",| ")[0]);

                try (Connection conn = DriverManager.getConnection(DB_URL)) {
                    conn.setAutoCommit(false);

                    // ✅ 1. МЕНЯЕМ роль в users
                    PreparedStatement psRole = conn.prepareStatement("UPDATE users SET role = ? WHERE id = ?");
                    psRole.setString(1, newRole);
                    psRole.setInt(2, userId);
                    int roleUpdated = psRole.executeUpdate();

                    // ✅ 2. ОЧИЩАЕМ СТАРЫЕ связи в зависимости от новой роли
                    if ("client".equals(newRole)) {
                        // ✅ Клиент → добавляем в clients, удаляем из installers
                        conn.createStatement().execute("DELETE FROM installers WHERE user_id = " + userId);
                        PreparedStatement psClient = conn.prepareStatement(
                                "INSERT OR IGNORE INTO clients(user_id, client_type) VALUES (?, 'individual')");
                        psClient.setLong(1, userId);
                        psClient.executeUpdate();
                    } else if ("installer".equals(newRole)) {
                        // ✅ Монтажник → добавляем в installers, удаляем из clients
                        conn.createStatement().execute("DELETE FROM clients WHERE user_id = " + userId);
                        String telegramTag = getUserUsernameFromId(conn, userId); // Функция ниже
                        PreparedStatement psInstaller = conn.prepareStatement(
                                "INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) VALUES (?, 1, ?)");
                        psInstaller.setLong(1, userId);
                        psInstaller.setString(2, telegramTag);
                        psInstaller.executeUpdate();
                    } else {
                        // ✅ Оператор/админ → убираем из clients/installers
                        conn.createStatement().execute("DELETE FROM clients WHERE user_id = " + userId);
                        conn.createStatement().execute("DELETE FROM installers WHERE user_id = " + userId);
                    }

                    conn.commit();

                    String roleEmoji = switch (newRole) {
                        case "client" -> "👤";
                        case "operator" -> "📞";
                        case "admin" -> "👑";
                        case "installer" -> "🔧";
                        default -> "❓";
                    };

                    sendText(chatId, "✅ " + roleEmoji + " " + newRole + " (обновлены связи)");

                } catch (SQLException e) {
                    sendText(chatId, "❌ Ошибка: " + e.getMessage());
                }

                tempData.remove(chatId);
                showAllUsers(chatId, 0);
                return;
            }

            case "installer_type_home", "installer_type_apartment", "installer_type_organization" -> {
                if (!"admin".equals(getUserRole(chatId))) {
                    sendText(chatId, "❌ Только администратор");
                    return;
                }

                int newTypeId = switch (data) {
                    case "installer_type_home" -> 1;  // Дома
                    case "installer_type_apartment" -> 2;  // Квартиры
                    case "installer_type_organization" -> 3;  // Организации
                    default -> 1;
                };

                // Извлекаем installerId из tempData
                String tempDataStr = tempData.get(chatId);
                int installerId = Integer.parseInt(tempDataStr.split("edit_installer_id=")[1]);

                try (Connection conn = DriverManager.getConnection(DB_URL)) {
                    // ✅ Обновляем тип работ
                    PreparedStatement ps = conn.prepareStatement("""
            UPDATE installers 
            SET request_type_id = ? 
            WHERE user_id = ?
        """);
                    ps.setInt(1, newTypeId);
                    ps.setInt(2, installerId);
                    int updated = ps.executeUpdate();

                    String typeName = switch (newTypeId) {
                        case 1 -> "🏠 Дома";
                        case 2 -> "🏢 Квартиры";
                        case 3 -> "🏢 Организации";
                        default -> "❓";
                    };

                    if (updated > 0) {
                        sendText(chatId, "✅ Тип работ: " + typeName);
                    } else {
                        sendText(chatId, "❌ Монтажник не найден");
                    }
                } catch (SQLException e) {
                    sendText(chatId, "❌ Ошибка БД");
                }

                tempData.remove(chatId);
                showAllInstallers(chatId, 0);  // Обновить список
                return;
            }

            case "save_installer_types" -> {
                try {
                    long adminChatId = chatId; // ✅ chatId вместо ADMIN_CHAT_ID
                    String tempDataStr = tempData.get(adminChatId);
                    if (tempDataStr == null) {
                        sendText(adminChatId, "❌ Нет данных пользователя");
                        return;
                    }

                    Map<String, String> dataset = parseRequestData(tempDataStr);
                    String userIdStr = dataset.get("edit_user_id");
                    if (userIdStr == null) {
                        sendText(adminChatId, "❌ Нет ID пользователя");
                        return;
                    }

                    int installerId = Integer.parseInt(userIdStr); // ✅ try-catch вокруг parseInt

                    // ✅ СБРОСИТЬ статусы заявок этого монтажника в модерацию (status_id=2)
                    try (Connection conn = DriverManager.getConnection(DB_URL)) {
                        PreparedStatement ps = conn.prepareStatement("""
                UPDATE requests SET status_id = 2 WHERE installer_id = ? AND status_id = 3
                """);
                        ps.setInt(1, installerId);
                        int updated = ps.executeUpdate();
                        sendText(adminChatId, "✅ Сохранено! Сброшено заявок: " + updated);
                    } catch (SQLException e) {
                        System.err.println("❌ SQL ошибка: " + e.getMessage());
                        sendText(adminChatId, "❌ Ошибка БД");
                    }

                    showAllUsers(adminChatId, 0);

                } catch (NumberFormatException e) {
                    sendText(chatId, "❌ Неверный ID пользователя");
                } catch (Exception e) {
                    System.err.println("❌ Неожиданная ошибка: " + e.getMessage());
                    sendText(chatId, "❌ Ошибка обработки");
                }
                return;
            }

            case "admin_installers" -> {
                if (!"admin".equals(getUserRole(chatId))) {
                    sendText(chatId, "❌ Только администратор");
                    return;
                }
                showAllInstallers(chatId, 0);
                return;
            }


            case "edit_type_home" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=1"));
                showEditTariffHome(chatId);
            }
            case "edit_type_apartment" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=2"));
                showEditTariffApartment(chatId);
            }
            case "edit_type_org" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=3"));
                showEditTariffOrg(chatId);
            }

            case "type_home" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=1"));
                showTariffHome(chatId);
            }
            case "type_apartment" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=2"));
                showTariffApartment(chatId);
            }
            case "type_org" -> {
                String currentData = tempData.get(chatId);
                tempData.put(chatId, currentData.replaceFirst(",typeid=\\d+", ",typeid=3"));
                showTariffOrg(chatId);
            }

            case "debug_installers" -> {
                try (Connection conn = DriverManager.getConnection(DB_URL);
                     PreparedStatement ps = conn.prepareStatement("""
             SELECT u.name, u.telegram_id, i.telegram_tag, i.request_type_id, rt.name 
             FROM users u JOIN installers i ON u.id=i.user_id 
             JOIN request_types rt ON i.request_type_id=rt.id""")) {

                    ResultSet rs = ps.executeQuery();
                    StringBuilder sb = new StringBuilder("🔧 Все монтажники:\n\n");
                    while (rs.next()) {
                        sb.append("👤 ").append(rs.getString("name"))
                                .append(" (").append(rs.getLong("telegram_id")).append(")")
                                .append(" @").append(rs.getString("telegram_tag"))
                                .append(" → ").append(rs.getString("name")).append("\n");
                    }
                    sendText(chatId, sb.toString());
                } catch (SQLException e) {
                    sendText(chatId, "Ошибка отладки");
                }
            }

            case "edit_name", "edit_phone", "edit_role", "edit_installer_types" -> {
                if (!"admin".equals(getUserRole(chatId))) {
                    sendText(chatId, "❌ Только администратор");
                    return;
                }
                handleUserEdit(chatId, data);
                return;
            }


            case "edit_type-or-tariff" -> {
                tempData.put(chatId, tempData.getOrDefault(chatId, "") + ",edit_mode=type");
                sendInlineMenu(chatId, "✏️ Новый тип заявки:", List.of(
                        "edit_type_home",      // Частный дом
                        "edit_type_apartment", // Квартиры
                        "edit_type_org"        // Организация
                ));
            }
            case "edit_tariff" -> {
                // ✅ Показываем тарифы ТЕКУЩЕГО типа заявки!
                String currentData = tempData.get(chatId);
                String currentType = parseRequestData(currentData).get("typeid");
                int typeId = currentType != null ? Integer.parseInt(currentType) : 1;

                switch(typeId) {
                    case 1 -> showEditTariffHome(chatId);      // Частный дом: ID 1-3
                    case 2 -> showEditTariffApartment(chatId); // Квартиры: ID 4-9
                    case 3 -> showEditTariffOrg(chatId);       // Организации: ID 10-13
                    default -> showEditTariffHome(chatId);
                }
            }
            case "edit_save" -> updateRequest(chatId);
            case "edit_address" -> {
                userStates.put(chatId, State.EDIT_REQUEST_ADDRESS);
                sendText(chatId, "✏️ Новый адрес:");
            }



            case "edit_cancel" -> showMyRequests(chatId);

            case "new_request" -> {
                System.out.println("🎯 new_request callback! Устанавливаем NEW_REQUEST_PHONE");
                userStates.put(chatId, State.NEW_REQUEST_PHONE);
                tempData.put(chatId, "");
                sendText(chatId, "📱 Введите телефон клиента (+7999...):");
                return;
            }


            case "edit_tariff_home_silver" -> saveEditTariff(chatId, 1, "type_home");
            case "edit_tariff_home_gold" -> saveEditTariff(chatId, 2, "type_home");
            case "edit_tariff_home_platinum" -> saveEditTariff(chatId, 3, "type_home");

// ✅ Квартиры
            case "edit_tariff_apart_199" -> saveEditTariff(chatId, 4, "type_apartment");
            case "edit_tariff_apart_350" -> saveEditTariff(chatId, 5, "type_apartment");
            case "edit_tariff_apart_450" -> saveEditTariff(chatId, 6, "type_apartment");
            case "edit_tariff_apart_550" -> saveEditTariff(chatId, 7, "type_apartment");
            case "edit_tariff_apart_750" -> saveEditTariff(chatId, 8, "type_apartment");
            case "edit_tariff_apart_imba" -> saveEditTariff(chatId, 9, "type_apartment");

// ✅ Организации
            case "edit_tariff_org_mb10" -> saveEditTariff(chatId, 10, "type_org");
            case "edit_tariff_org_mb20" -> {
                System.out.println("🎉 saveEditTariff(11, type_org) СРАБОТАЛ!");
                saveEditTariff(chatId, 11, "type_org");
            }
            case "edit_tariff_org_mb50" -> saveEditTariff(chatId, 12, "type_org");
            case "edit_tariff_org_mb70" -> saveEditTariff(chatId, 13, "type_org");

            // ✅ Частные дома
            case "tariff_home_silver" -> saveTariff(chatId, 1, "type_home");
            case "tariff_home_gold" -> saveTariff(chatId, 2, "type_home");
            case "tariff_home_platinum" -> saveTariff(chatId, 3, "type_home");

// ✅ Квартиры
            case "tariff_apart_199" -> saveTariff(chatId, 4, "type_apartment");
            case "tariff_apart_350" -> saveTariff(chatId, 5, "type_apartment");
            case "tariff_apart_450" -> saveTariff(chatId, 6, "type_apartment");
            case "tariff_apart_550" -> saveTariff(chatId, 7, "type_apartment");
            case "tariff_apart_750" -> saveTariff(chatId, 8, "type_apartment");
            case "tariff_apart_imba" -> saveTariff(chatId, 9, "type_apartment");

// ✅ Организации
            case "tariff_org_mb10" -> saveTariff(chatId, 10, "type_org");
            case "tariff_org_mb20" -> saveTariff(chatId, 11, "type_org");
            case "tariff_org_mb50" -> saveTariff(chatId, 12, "type_org");
            case "tariff_org_mb70" -> saveTariff(chatId, 13, "type_org");


            case "requests" -> {
                System.out.println("✅ requests НАЙДЕН!");
                showOperatorRequests(chatId);
            }
            case "my_requests" -> {
                System.out.println("✅ my_requests НАЙДЕН!");
                showMyRequests(chatId);
            }
            case "register" -> {
                System.out.println("✅ register НАЙДЕН!");
                startRegistration(chatId);
            }
            case "stats" -> {
                System.out.println("✅ stats НАЙДЕН!");
                showStats(chatId);
            }
            case "search_menu" -> sendText(chatId, "🔍 Введите /search имя_клиента");
            case "limit_info" -> {
                String role = getUserRole(chatId);
                if ("installer".equals(role)) {
                    showInstallerLimitInfo(chatId);

                }
                else {
                    sendText(chatId,
                            "⏳ У вас уже 3 активные заявки!\n" +
                                    "Дождитесь обработки или обратитесь к оператору.");
                }
            }
            case "admin_users" -> {
                if (!"admin".equals(getUserRole(chatId))) {
                    sendText(chatId, "❌ Только для администратора");
                    return;
                }
                showAllUsers(chatId, 0);
            }



        }
        switch (parts[0]) {
            case "delete" -> confirmDeleteRequest(chatId, Integer.parseInt(parts[1]));
            case "deleteconfirm" -> deleteRequest(chatId, Integer.parseInt(parts[1]));
            case "installeredit" -> {
                if (!"admin".equals(getUserRole(chatId)) || parts.length != 2) {
                    sendText(chatId, "❌ Только администратор");
                    return;
                }
                int installerId = Integer.parseInt(parts[1]);
                tempData.put(chatId, "edit_installer_id=" + installerId);
                sendInlineMenu(chatId, "🔧 Изменить тип работ:",
                        List.of("installer_type_home", "installer_type_apartment", "installer_type_organization"));
                return;
            }


            case "useredit" -> {
                int userId = Integer.parseInt(parts[1]);
                tempData.put(chatId, "edit_user_id=" + userId);
                sendInlineMenu(chatId, "✏️ Что редактировать?",
                        List.of("edit_name", "edit_phone", "edit_role"));

            return;
        }
            case "role" -> {
                String roleData = tempData.get(chatId);
                if (roleData != null) {
                    completeRegistration(chatId, roleData, parts[1]);
                }
            }




            case "assign" -> {
                if (parts.length >= 3 && "menu".equals(parts[1])) {
                    showAssignMenu(chatId, Integer.parseInt(parts[2]));
                } else {
                    // ✅ ПОЛНЫЙ тег: assign_1_petrov_install → installerTag = "petrov_install"
                    String installerTag = String.join("_", java.util.Arrays.copyOfRange(parts, 2, parts.length));
                    int requestId = Integer.parseInt(parts[1]);
                    assignInstaller(chatId, requestId, installerTag);
                }
            }

            case "edit" -> editRequest(chatId, Integer.parseInt(parts[1]));
            case "complete" -> completeRequest(chatId, Integer.parseInt(parts[1]));
            case "view" -> showRequestDetails(chatId, parts[1]);
            case "back", "back_menu" -> sendMainMenu(chatId, getUserRole(chatId));
        }
    }

    // ====== ОСНОВНЫЕ ФУНКЦИИ ======


    private void sendMainMenu(long chatId, String role) {
        List<List<InlineKeyboardButton>> buttons = new ArrayList<>();

        switch (role == null ? "unknown" : role) {
            case "admin" -> {
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📝 Новая заявка").callbackData("new_request").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📋 Все заявки").callbackData("requests").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📊 Статистика").callbackData("stats").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("🔍 Поиск").callbackData("search_menu").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("👥 Пользователи").callbackData("admin_users").build()
                ));


            }

            case "operator" -> {
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📝 Новая заявка").callbackData("new_request").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📋 Новые заявки").callbackData("requests").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📋 Мои заявки").callbackData("my_requests").build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("🔍 Поиск").callbackData("search_menu").build()
                ));
            }

            case "client" -> {
                // Кнопка новой заявки с проверкой лимита
                String newReqText = canClientCreateRequest(chatId) ? "📝 Новая заявка" : "⏳ Лимит заявок (3/3)";
                String newReqData = canClientCreateRequest(chatId) ? "new_request" : "limit_info";

                buttons.add(List.of(
                        InlineKeyboardButton.builder()
                                .text(newReqText)
                                .callbackData(newReqData)
                                .build()
                ));
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📋 Мои заявки").callbackData("my_requests").build()
                ));
            }

            case "installer" -> {
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📋 Мои заявки").callbackData("my_requests").build()
                ));
            }

            default -> {
                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("📝 Регистрация").callbackData("register").build()
                ));
            }
        }

        // Добавить кнопку отладки для админа
        if ("admin".equals(role)) {
            buttons.add(List.of(
                    InlineKeyboardButton.builder()
                            .text("🔧 Отладка монтажников")
                            .callbackData("admin_installers")
                            .build()
            ));
        }

        // Заголовок меню
        String title = switch (role == null ? "unknown" : role) {
            case "admin" -> "👑 АДМИН ПАНЕЛЬ";
            case "operator" -> "👨‍💼 ОПЕРАТОР";
            case "client" -> "👋 КЛИЕНТ";
            case "installer" -> "🔧 МОНТАЖНИК";
            default -> "👤 ГОСТЬ";
        };

        InlineKeyboardMarkup markup = buttons.isEmpty() ? null :
                InlineKeyboardMarkup.builder().keyboard(buttons).build();

        sendMessage(chatId, title, markup);
    }

    private void startRegistration(long chatId) {
        userStates.put(chatId, State.REGISTER_PHONE);
        tempData.put(chatId, "");
        sendText(chatId, "📱 Введите телефон (+7XXXXXXXXXX):");
    }

    private void completeRegistration(long chatId, String data, String role) {
        String[] parts = data.split(",");
        String phone = parts[0].split("=")[1];
        String name = parts[1].split("=")[1];

        long userId = 0;  // ← ДОБАВИТЬ объявление переменной

        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            conn.setAutoCommit(false);

            // 1. Создать/найти пользователя
            PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO users(telegram_id, role, name, phone) VALUES(?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);  // ← ПОЛУЧИМ ID
            ps.setLong(1, chatId);
            ps.setString(2, role);
            ps.setString(3, name);
            ps.setString(4, phone);
            ps.executeUpdate();

            // 2. Получить ID пользователя
            ResultSet rsKeys = ps.getGeneratedKeys();
            if (rsKeys.next()) {
                userId = rsKeys.getLong(1);
            } else {
                // Если INSERT не сработал (уже существовал), найти ID
                PreparedStatement psFind = conn.prepareStatement(
                        "SELECT id FROM users WHERE telegram_id = ?");
                psFind.setLong(1, chatId);
                ResultSet rsFind = psFind.executeQuery();
                if (rsFind.next()) {
                    userId = rsFind.getLong("id");
                }
            }

            // 3. Клиент
            if ("client".equals(role)) {
                PreparedStatement psClient = conn.prepareStatement(
                        "INSERT OR IGNORE INTO clients(user_id, client_type) VALUES (?, 'individual')");
                psClient.setLong(1, userId);
                psClient.executeUpdate();
            }

            // 4. ✅ МОНТАЖНИК - авторегистрация в installers
            if ("installer".equals(role)) {
                // ✅ Реальный username из Telegram!
                String telegramTag = getUserUsername(chatId);

                PreparedStatement psInstaller = conn.prepareStatement(
                        "INSERT OR IGNORE INTO installers (user_id, request_type_id, telegram_tag) VALUES (?, 1, ?)");
                psInstaller.setLong(1, userId);
                psInstaller.setString(2, telegramTag);
                psInstaller.executeUpdate();

                System.out.println("✅ Монтажник " + telegramTag + " (chatId=" + chatId + ") добавлен");
            }


            conn.commit();
            // Кнопка "В меню" вместо простого текста
            List<List<InlineKeyboardButton>> buttons = new ArrayList<>();
            buttons.add(List.of(
                    InlineKeyboardButton.builder()
                            .text("🏠 Главное меню")
                            .callbackData("back_menu")
                            .build()
            ));

            InlineKeyboardMarkup markup = InlineKeyboardMarkup.builder()
                    .keyboard(buttons)
                    .build();

            sendMessage(chatId, "✅ Регистрация завершена как " + role + "!", markup);

            try {
                conn.rollback();
            } catch (Exception ignored) {}
        } catch (SQLException e) {
            e.printStackTrace();
            sendText(chatId, "❌ Ошибка регистрации");

        }

        userStates.remove(chatId);
        tempData.remove(chatId);
    }

    private String getUserUsername(long chatId) {
        try {
            // Telegram API: getChat
            var getChat = GetChat.builder()
                    .chatId(chatId)
                    .build();

            Chat chat = execute(getChat);  // Telegram метод

            if (chat.getUserName() != null) {
                return "@" + chat.getUserName();
            }

            // Fallback: генерируем из имени
            return generateInstallerTag("Unknown User");

        } catch (TelegramApiException e) {
            System.out.println("Не удалось получить username: " + e.getMessage());
            return generateInstallerTag("user");
        }
    }

    private String getUserUsernameFromId(Connection conn, int userId) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(
                "SELECT telegram_id FROM users WHERE id = ?");
        ps.setInt(1, userId);
        ResultSet rs = ps.executeQuery();
        if (rs.next()) {
            long telegramId = rs.getLong("telegram_id");
            // ✅ Можно запросить username через Telegram API или использовать telegram_id
            return "tg" + telegramId;
        }
        return "unknown";
    }

    private String getUserRole(long chatId) {
        if (chatId == ADMIN_CHAT_ID) {
            return "admin";
        }

        // Обычная проверка БД
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement(
                    "SELECT role FROM users WHERE telegram_id = ?");
            ps.setLong(1, chatId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                return rs.getString("role");
            }
            return "client"; // Дефолт
        } catch (SQLException e) {
            System.err.println("❌ getUserRole: " + e.getMessage());
            return "client";
        }
    }

    private boolean canClientCreateRequest(long chatId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM requests r " +
                             "JOIN clients c ON r.client_id = c.user_id " +
                             "JOIN users u ON c.user_id = u.id " +
                             "WHERE u.telegram_id = ? AND r.status_id IN (1,2,3)")) {  // new, moderated, assigned

            ps.setLong(1, chatId);
            ResultSet rs = ps.executeQuery();
            rs.next();
            int activeCount = rs.getInt(1);
            return activeCount < 3;
        } catch (SQLException e) {
            e.printStackTrace();
            return false;
        }
    }

    private long getOrCreateClientByTelegram(Connection conn, long chatId) throws SQLException {
        // 1. Создать/найти пользователя
        PreparedStatement psUser = conn.prepareStatement("""
        INSERT OR IGNORE INTO users (telegram_id, role, name, phone) 
        VALUES (?, 'client', ?, '+7')
        """, Statement.RETURN_GENERATED_KEYS);
        psUser.setLong(1, chatId);
        psUser.setString(2, "Клиент " + chatId);
        psUser.executeUpdate();

        // 2. Получить ID пользователя
        PreparedStatement psFind = conn.prepareStatement("SELECT id FROM users WHERE telegram_id = ?");
        psFind.setLong(1, chatId);
        ResultSet rs = psFind.executeQuery();

        if (!rs.next()) {
            throw new SQLException("Не удалось найти/создать пользователя");
        }
        long userId = rs.getLong("id");

        // 3. Создать клиента
        PreparedStatement psClient = conn.prepareStatement("""
        INSERT OR IGNORE INTO clients (user_id, client_type) 
        VALUES (?, 'individual')
        """);
        psClient.setLong(1, userId);
        psClient.executeUpdate();

        return userId;
    }

    private void saveUserName(long chatId, int userId, String newName) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement("""
            UPDATE users SET name = ? WHERE id = ?
        """);
            ps.setString(1, newName);
            ps.setInt(2, userId);
            ps.executeUpdate();
            sendText(chatId, "✅ Имя обновлено: " + newName);
        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка сохранения имени");
        }
        tempData.remove(chatId);
        userStates.remove(chatId);
        showAllUsers(chatId, 0);
    }

    private void saveUserPhone(long chatId, int userId, String newPhone) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement("""
            UPDATE users SET phone = ? WHERE id = ?
        """);
            ps.setString(1, newPhone);
            ps.setInt(2, userId);
            int updated = ps.executeUpdate();

            if (updated > 0) {
                sendText(chatId, "✅ Телефон обновлен: " + newPhone);
            } else {
                sendText(chatId, "❌ Пользователь не найден");
            }
        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка сохранения телефона");
        }
        tempData.remove(chatId);
        userStates.remove(chatId);
        showAllUsers(chatId, 0);
    }

    private void getUserTagFromTelegram(long chatId, long telegramId) {
        try {
            // ✅ ОСНОВНАЯ МАГИЯ - получаем username прямо из Telegram!
            Chat userChat = execute(new GetChat(String.valueOf(telegramId)));  // ← ЭТО РАБОТАЛО!

            String username = userChat.getUserName();
            String firstName = userChat.getFirstName();
            String lastName = userChat.getLastName();

            if (username != null) {
                sendText(chatId, String.format(
                        "✅ **ID %d**\n" +
                                "👤 **@%s**\n" +
                                "📝 %s %s",
                        telegramId, username, firstName, lastName != null ? lastName : ""
                ));
            } else {
                sendText(chatId, String.format(
                        "ℹ️ **ID %d**\n" +
                                "👤 %s %s\n" +
                                "❌ **Username отсутствует** (нужен @username)",
                        telegramId, firstName, lastName != null ? lastName : ""
                ));
            }

        } catch (TelegramApiRequestException e) {
            if (e.getApiResponse().contains("chat not found")) {
                sendText(chatId, String.format(
                        "❌ **ID %d** не найден\n💡 Попроси пользователя написать боту",
                        telegramId
                ));
            } else {
                sendText(chatId, "❌ Ошибка Telegram API: " + e.getMessage());
            }
        } catch (Exception e) {
            sendText(chatId, "❌ Ошибка: " + e.getMessage());
        }
    }

    private void handleUserEdit(long chatId, String callbackData) {
        // ✅ Извлекаем ID пользователя из tempData
        String tempDataStr = tempData.get(chatId);
        if (tempDataStr == null || !tempDataStr.contains("edit_user_id=")) {
            sendText(chatId, "❌ Нет выбранного пользователя");
            showAllUsers(chatId, 0);
            return;
        }
        String[] parts = callbackData.split("_");
        try {
            int userId = Integer.parseInt(tempDataStr.split("edit_user_id=")[1].split(",")[0]);

            switch (callbackData) {
                case "edit_name" -> {
                    userStates.put(chatId, State.EDIT_USER_NAME);
                    sendText(chatId, "✏️ Введите новое ФИО пользователя (если организация - ИП или ООО) #" + userId + ":");
                }
                case "edit_phone" -> {
                    userStates.put(chatId, State.EDIT_USER_PHONE);
                    sendText(chatId, "📱 Введите новый телефон (+79991234567):");
                }
                case "edit_role" -> {
                    if (!"admin".equals(getUserRole(chatId))) {
                        sendText(chatId, "❌ Только админ");
                        return;
                    }
                    tempData.put(chatId, tempData.getOrDefault(chatId, "") + ",edit_mode=role");
                    sendInlineMenu(chatId, "🎭 Новая роль:",
                            List.of("role_client", "role_operator", "role_admin", "role_installer"));
                    return;
                }

                case "edit_installer_types" -> {
                    tempData.put(chatId, tempDataStr + ",edit_mode=installer_types");
                    sendText(chatId, "🔧 Введите типы работ через запятую (1,2,3):");
                    userStates.put(chatId, State.EDIT_INSTALLER_TYPES);
                }

                default -> {
                    sendText(chatId, "❌ Неизвестное действие");
                }
            }

        } catch (Exception e) {
            System.err.println("❌ handleUserEdit ошибка: " + e.getMessage());
            sendText(chatId, "❌ Ошибка редактирования");
            showAllUsers(chatId, 0);
        }
    }

    private void clearUserState(long chatId) {
        userStates.remove(chatId);
        tempData.remove(chatId);
    }

    private void saveEditTariff(long chatId, int tariffId, String typeCallback) {
        System.out.println("🔍 saveEditTariff: tariffId=" + tariffId + ", typeCallback=" + typeCallback);

        String currentData = tempData.get(chatId);
        System.out.println("🔍 tempData: " + currentData);

        if (currentData == null) {
            sendText(chatId, "❌ Нет данных для редактирования!");
            return;
        }

        Map<String, String> data = parseRequestData(currentData);
        System.out.println("🔍 parsed data: " + data);

        String editIdStr = data.get("edit_id");
        if (editIdStr == null) {
            sendText(chatId, "❌ ID заявки не найден в tempData!");
            return;
        }

        int requestId;
        try {
            requestId = Integer.parseInt(editIdStr);
        } catch (NumberFormatException e) {
            sendText(chatId, "❌ Неверный ID заявки: " + editIdStr);
            return;
        }

        int typeId = switch(typeCallback) {
            case "type_home" -> 1;
            case "type_apartment" -> 2;
            case "type_org" -> 3;
            default -> 1;
        };

        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement(
                    "UPDATE requests SET tariff_id = ?, type_id = ? WHERE id = ?"
            );
            ps.setInt(1, tariffId);
            ps.setInt(2, typeId);
            ps.setInt(3, requestId);
            int updated = ps.executeUpdate();

            System.out.println("🔍 БД обновлено строк: " + updated);

            if (updated > 0) {
                sendText(chatId, String.format("✅ Заявка #%d:\n🏠 Тип=%d\n📦 Тариф=%d", requestId, typeId, tariffId));
            } else {
                sendText(chatId, "❌ Заявка #" + requestId + " не найдена в БД");
            }
        } catch (SQLException e) {
            System.out.println("❌ SQL Error: " + e.getMessage());
            sendText(chatId, "❌ БД ошибка: " + e.getMessage());
        }

        // ✅ Меню редактирования
        sendInlineMenu(chatId, "✅ Сохранено!", List.of("edit_cancel"));
    }

    private void saveTariff(long chatId, int tariffId, String typeCallback) {
        String currentData = tempData.get(chatId);
        int typeId = switch (typeCallback) {
            case "type_home" -> 1;
            case "type_apartment" -> 2;
            case "type_org" -> 3;
            default -> 1;
        };

        tempData.put(chatId, currentData + ",type_id=" + typeId + ",tariff_id=" + tariffId);
        userStates.put(chatId, State.NEW_REQUEST_COMMENT);
        sendText(chatId, "📝 Комментарий (/skip):");
    }

    private void showAllUsers(long chatId, int page) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement("""
            SELECT id, telegram_id, name, phone, role 
            FROM users 
            ORDER BY id DESC 
            LIMIT 10 OFFSET ?
        """);
            ps.setInt(1, page * 10);
            ResultSet rs = ps.executeQuery();

            List<String> buttons = new ArrayList<>();
            StringBuilder sb = new StringBuilder("👥 Пользователи (стр " + (page + 1) + "):\n\n");
            boolean hasUsers = false;

            while (rs.next()) {
                hasUsers = true;
                int id = rs.getInt("id");
                long telegramId = rs.getLong("telegram_id");
                String name = rs.getString("name");
                String phone = rs.getString("phone");
                String role = rs.getString("role");

                // ✅ ЭМОДЗИ для ролей
                String roleEmoji = switch (role) {
                    case "client" -> "👤";
                    case "operator" -> "📞";
                    case "admin" -> "👑";
                    case "installer" -> "🔧";
                    default -> "❓";
                };

                sb.append(String.format(
                        "%s 🆔 #%d\n👤 %s\n🆔 TG: %s\n📱 %s\n\n",
                        roleEmoji, id, name, telegramId, phone != null ? phone : "-"
                ));

                buttons.add("useredit_" + id);
            }

            if (!hasUsers) {
                sb.append("❌ Пользователи не найдены");
                sendText(chatId, sb.toString());
                return;
            }

            buttons.add("admin_users"); // Обновить
            sendInlineMenu(chatId, sb.toString(), buttons);

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка: " + e.getMessage());
        }
    }

    private void showInstallerLimitInfo(long chatId) {
        String role = getUserRole(chatId);
        if (!"installer".equals(role)) {
            sendText(chatId, "❓ Только для монтажников");
            return;
        }

        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement psStats = conn.prepareStatement("""
            SELECT i.request_type_id, 
                   COUNT(CASE WHEN r.status_id = 3 AND date(r.created_at) = date('now') THEN 1 END) as today_active,
                   COUNT(CASE WHEN r.status_id = 4 AND date(r.created_at) = date('now') THEN 1 END) as today_completed
            FROM installers i 
            LEFT JOIN requests r ON r.installer_id = i.user_id
            WHERE i.user_id = (SELECT id FROM users WHERE telegram_id = ?)
            GROUP BY i.request_type_id
            """);

            psStats.setLong(1, chatId);
            ResultSet rs = psStats.executeQuery();

            StringBuilder sb = new StringBuilder("📊 ЛИМИТЫ МОНТАЖНИКА:\n\n");

            while (rs.next()) {
                int typeId = rs.getInt("request_type_id");
                int active = rs.getInt("today_active");
                int completed = rs.getInt("today_completed");

                // ✅ ВЫНЕСТИ switch ВНЕ цикла
                int minReq = getMinRequired(typeId);  // Новый метод

                String typeName = switch (typeId) {
                    case 1 -> "🏠 Дома";
                    case 2 -> "🏢 Квартиры";
                    case 3 -> "🏢 Организации";
                    default -> "❓ Тип " + typeId;
                };

                sb.append(typeName).append(":\n");
                sb.append("✅ Активных сегодня: ").append(active).append("/").append(minReq).append("\n");
                sb.append("✅ Завершено сегодня: ").append(completed).append("\n");
                sb.append(active >= minReq ? "✅ МОЖНО завершать!" : "❌ Нужны еще заявки\n").append("\n");
            }

            sb.append("🎯 Нужно ≥ минимума активных заявок типа!");

            List<List<InlineKeyboardButton>> buttons = List.of(
                    List.of(InlineKeyboardButton.builder()
                            .text("🔧 Мои заявки")
                            .callbackData("my_requests")
                            .build())
            );

            sendMessage(chatId, sb.toString(),
                    InlineKeyboardMarkup.builder().keyboard(buttons).build());

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка");
            e.printStackTrace();
        }
    }

    private void showTariffHome(long chatId) {
        // ✅ Частные дома
        sendInlineMenu(chatId, "🏠 Тарифы для частных домов:\n1. Серебряный (500 руб./мес., 100 Мбит/с.)\n2. Золотой (1000 руб./мес., 300 Мбит/с.)"
                + "\n3. Платиновый (1500 руб./мес., 500 Мбит/с.)", List.of(
                "tariff_home_silver",     // Серебряный (500 руб./мес., 100 Мбит/с.)
                "tariff_home_gold",       // Золотой (1000 руб./мес., 300 Мбит/с.)
                "tariff_home_platinum"    // Платиновый (1500 руб./мес., 500 Мбит/с.)
        ));
    }

    private void showTariffApartment(long chatId) {
        // ✅ Квартиры
        sendInlineMenu(chatId, "🏢 Тарифы для квартир: \n1 - Домашний за 199 (199 руб./мес., 20 Мбит/c.)\n" +
                "2 - Домашний за 350 (350 руб./мес., 40 Мбит/c.)\n" +
                "3 - Домашний за 450 (450 руб./мес., 70 Мбит/c.)\n" +
                "4 - Домашний за 550 (550 руб./мес., 100 Мбит/c.)\n" +
                "5 - Домашний за 750 (750 руб./мес., 300 Мбит/c.)\n" +
                "6 - \"Имба\" (1500 руб./мес., 1000 Мбит/c.)", List.of(
                "tariff_apart_199",       // Домашний за 199 (199 руб./мес., 20 Мбит/с.)
                "tariff_apart_350",       // Домашний за 350 (350 руб./мес., 40 Мбит/с.)
                "tariff_apart_450",       // Домашний за 450 (450 руб./мес., 70 Мбит/с.)
                "tariff_apart_550",       // Домашний за 550 (550 руб./мес., 100 Мбит/с.)
                "tariff_apart_750",       // Домашний за 750 (750 руб./мес., 300 Мбит/с.)
                "tariff_apart_imba"       // "Имба" (1500 руб./мес., 1000 Мбит/с.)
        ));
    }

    private void showTariffOrg(long chatId) {
        // ✅ Организации
        sendInlineMenu(chatId, "🏢 Тарифы для организаций:\n1 - Малый бизнес 10 (1100 руб./мес, 10 мбит/сек)\n" +
                "2 - Малый бизнес 20 (2200 руб./мес, 20 мбит/сек)\n" +
                "3 - Малый бизнес 50 (5000 руб./мес, 50 мбит/сек)\n" +
                "4 - Малый бизнес 70 (9900 руб./мес, 70 мбит/сек)", List.of(
                "tariff_org_mb10",        // Малый бизнес 10 (1100 руб./мес, 10 Мбит/сек)
                "tariff_org_mb20",        // Малый бизнес 20 (2200 руб./мес, 20 Мбит/сек)
                "tariff_org_mb50",        // Малый бизнес 50 (5000 руб./мес, 50 Мбит/сек)
                "tariff_org_mb70"         // Малый бизнес 70 (9900 руб./мес, 70 Мбит/сек)
        ));
    }

    private void showEditTariffHome(long chatId) {
        // ✅ Частные дома
        sendInlineMenu(chatId, "🏠 Тарифы для частных домов:\n1. Серебряный (500 руб./мес., 100 Мбит/с.)\n2. Золотой (1000 руб./мес., 300 Мбит/с.)"
                + "\n3. Платиновый (1500 руб./мес., 500 Мбит/с.)", List.of(
                "edit_tariff_home_silver",     // Серебряный (500 руб./мес., 100 Мбит/с.)
                "edit_tariff_home_gold",       // Золотой (1000 руб./мес., 300 Мбит/с.)
                "edit_tariff_home_platinum"    // Платиновый (1500 руб./мес., 500 Мбит/с.)
        ));
    }

    private void showEditTariffApartment(long chatId) {
        // ✅ Квартиры
        sendInlineMenu(chatId, "🏢 Тарифы для квартир: \n1 - Домашний за 199 (199 руб./мес., 20 Мбит/c.)\n" +
                "2 - Домашний за 350 (350 руб./мес., 40 Мбит/c.)\n" +
                "3 - Домашний за 450 (450 руб./мес., 70 Мбит/c.)\n" +
                "4 - Домашний за 550 (550 руб./мес., 100 Мбит/c.)\n" +
                "5 - Домашний за 750 (750 руб./мес., 300 Мбит/c.)\n" +
                "6 - \"Имба\" (1500 руб./мес., 1000 Мбит/c.)", List.of(
                "edit_tariff_apart_199",       // Домашний за 199 (199 руб./мес., 20 Мбит/с.)
                "edit_tariff_apart_350",       // Домашний за 350 (350 руб./мес., 40 Мбит/с.)
                "edit_tariff_apart_450",       // Домашний за 450 (450 руб./мес., 70 Мбит/с.)
                "edit_tariff_apart_550",       // Домашний за 550 (550 руб./мес., 100 Мбит/с.)
                "edit_tariff_apart_750",       // Домашний за 750 (750 руб./мес., 300 Мбит/с.)
                "edit_tariff_apart_imba"       // "Имба" (1500 руб./мес., 1000 Мбит/с.)
        ));
    }

    private void showEditTariffOrg(long chatId) {
        // ✅ Организации
        sendInlineMenu(chatId, "🏢 Тарифы для организаций:\n1 - Малый бизнес 10 (1100 руб./мес, 10 мбит/сек)\n" +
                "2 - Малый бизнес 20 (2200 руб./мес, 20 мбит/сек)\n" +
                "3 - Малый бизнес 50 (5000 руб./мес, 50 мбит/сек)\n" +
                "4 - Малый бизнес 70 (9900 руб./мес, 70 мбит/сек)", List.of(
                "edit_tariff_org_mb10",        // Малый бизнес 10 (1100 руб./мес, 10 Мбит/сек)
                "edit_tariff_org_mb20",        // Малый бизнес 20 (2200 руб./мес, 20 Мбит/сек)
                "edit_tariff_org_mb50",        // Малый бизнес 50 (5000 руб./мес, 50 Мбит/сек)
                "edit_tariff_org_mb70"         // Малый бизнес 70 (9900 руб./мес, 70 Мбит/сек)
        ));
    }

    private void showAllInstallers(long chatId, int page) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement("""
            SELECT u.id, u.name, u.telegram_id, i.telegram_tag, i.request_type_id, rt.name 
            FROM users u 
            JOIN installers i ON u.id = i.user_id 
            JOIN request_types rt ON i.request_type_id = rt.id
            ORDER BY u.id DESC 
            LIMIT 10 OFFSET ?
        """);
            ps.setInt(1, page * 10);
            ResultSet rs = ps.executeQuery();

            List<String> buttons = new ArrayList<>();
            StringBuilder sb = new StringBuilder("🔧 Монтажники (стр " + (page + 1) + "):\n\n");
            boolean hasInstallers = false;

            while (rs.next()) {
                hasInstallers = true;
                int userId = rs.getInt("id");
                String name = rs.getString("name");
                long telegramId = rs.getLong("telegram_id");
                String telegramTag = rs.getString("telegram_tag");
                int typeId = rs.getInt("request_type_id");  // ✅ Добавь!
                String typeName = " ";

                // ✅ ЭМОДЗИ для типов работ
                String typeEmoji = switch (typeId) {
                    case 1 -> "🏠 Частные дома";      // Дома
                    case 2 -> "🏢 Квартиры";      // Квартиры
                    case 3 -> "🏢 Организации";      // Организации
                    default -> "📋";
                };

                sb.append(String.format(
                        "🔧 #%s\n👤 %s\n🆔 TG: %s\n🏷️ @%s\n%s %s\n\n",
                        userId, name, telegramId, telegramTag, typeEmoji, typeName
                ));

                buttons.add("installeredit_" + userId);
            }

            if (!hasInstallers) {
                sb.append("❌ Монтажники не найдены");
            }

            buttons.add("admin_installers");
            sendInlineMenu(chatId, sb.toString(), buttons);

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка: " + e.getMessage());
        }
    }

    private void showOperatorRequests(long chatId, int page) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT r.id, r.address, r.phone, r.client_name, 
                    t.name as tariff_name, rt.name as type_name, rs.name as status_name,
                    r.status_id, r.type_id,
                    u.name as installer_name, r.created_at
             FROM requests r 
             JOIN tariffs t ON r.tariff_id = t.id 
             JOIN request_types rt ON r.type_id = rt.id
             JOIN request_statuses rs ON r.status_id = rs.id
             LEFT JOIN users u ON r.installer_id = u.id
             ORDER BY r.status_id ASC, r.created_at DESC 
             LIMIT 5 OFFSET ?
             """)) {

            ps.setInt(1, page * 5);
            ResultSet rs = ps.executeQuery();

            // Подсчет общего количества страниц
            try (PreparedStatement psCount = conn.prepareStatement("SELECT COUNT(*) as total FROM requests")) {
                ResultSet rsCount = psCount.executeQuery();
                rsCount.next();
                int totalRequests = rsCount.getInt("total");
                int totalPages = (totalRequests + 4) / 5; // ceiling division
                showRequestsPage(chatId, rs, page, totalPages, "operator");
            }

        } catch (SQLException e) {
            System.out.println("❌ SQL ОШИБКА: " + e.getMessage());
            sendText(chatId, "❌ Ошибка загрузки заявок");
        }
    }
    // Первая загрузка (page = 0)
    private void showOperatorRequests(long chatId) {
        showOperatorRequests(chatId, 0);
    }

    private void showMyRequests(long chatId) {
        String role = getUserRole(chatId);

        try (Connection conn = DriverManager.getConnection(DB_URL)) {

            if ("installer".equals(role)) {
                // ✅ СТАТИСТИКА ЛИМИТОВ (без изменений)
                PreparedStatement psStats = conn.prepareStatement("""
        SELECT i.request_type_id, COUNT(r.id) as active_count
        FROM installers i 
        LEFT JOIN requests r ON r.installer_id = i.user_id 
            AND r.status_id = 3 
            AND date(r.created_at) = date('now')
        WHERE i.user_id = (SELECT id FROM users WHERE telegram_id = ?)
        GROUP BY i.request_type_id
    """);
                psStats.setLong(1, chatId);
                ResultSet rsStats = psStats.executeQuery();

                StringBuilder sb = new StringBuilder("🔧 Мои заявки:\n\n📊 ЛИМИТЫ:\n");
                Map<Integer, Integer> stats = new HashMap<>();
                while (rsStats.next()) {
                    stats.put(rsStats.getInt("request_type_id"), rsStats.getInt("active_count"));
                }
                sb.append("🏠 Дома: ").append(stats.getOrDefault(1,0)).append("/2\n");
                sb.append("🏢 Квартиры: ").append(stats.getOrDefault(2,0)).append("/4\n");
                sb.append("🏢 Организации: ").append(stats.getOrDefault(3,0)).append("/3\n\n");

                // ✅ ТОЛЬКО ИЗ requests - БЕЗ JOIN clients!
                PreparedStatement psRequests = conn.prepareStatement("""
        SELECT r.*, 
               rt.name as type_name, 
               t.name as tariff_name
        FROM requests r 
        JOIN request_types rt ON r.type_id = rt.id
        JOIN tariffs t ON r.tariff_id = t.id
        WHERE r.installer_id = (SELECT id FROM users WHERE telegram_id = ?)
        AND r.status_id = 3
        ORDER BY r.created_at DESC
    """);
                psRequests.setLong(1, chatId);
                ResultSet rsRequests = psRequests.executeQuery();

                List<List<InlineKeyboardButton>> buttons = new ArrayList<>();
                boolean hasRequests = false;

                while (rsRequests.next()) {
                    hasRequests = true;
                    int reqId = rsRequests.getInt("id");
                    int typeId = rsRequests.getInt("type_id");

                    // ✅ ✅ ВСЕ ДАННЫЕ ИЗ requests (уже есть!)
                    sb.append("⏳ #").append(reqId).append(" (").append(rsRequests.getString("type_name")).append(")\n")
                            .append("👤 ").append(rsRequests.getString("client_name")).append("\n")      // ✅ из requests!
                            .append("📞 ").append(rsRequests.getString("phone")).append("\n")            // ✅ из requests!
                            .append("📍 ").append(rsRequests.getString("address")).append("\n")
                            .append("💰 ").append(rsRequests.getString("tariff_name")).append("\n")
                            .append("📅 ").append(rsRequests.getString("created_at")).append("\n");

                    // ✅ Дополнительные поля из requests
                    String org = rsRequests.getString("organization");
                    if (org != null && !org.isEmpty()) {
                        sb.append("🏢 ").append(org).append("\n");
                    }
                    String comment = rsRequests.getString("comment");
                    if (comment != null && !comment.isEmpty()) {
                        sb.append("💬 ").append(comment).append("\n");
                    }
                    sb.append("\n");

                    // Кнопки
                    if (canInstallerCompleteRequest(chatId, typeId)) {
                        buttons.add(List.of(InlineKeyboardButton.builder()
                                .text("✅ Завершить #" + reqId)
                                .callbackData("complete_" + reqId)
                                .build()));
                    } else {
                        buttons.add(List.of(InlineKeyboardButton.builder()
                                .text("⏳ Лимит: " + stats.getOrDefault(typeId, 0) + "/min")
                                .callbackData("limit_info")
                                .build()));
                    }
                }

                if (!hasRequests) {
                    sb.append("✅ Нет назначенных заявок");
                }

                buttons.add(List.of(InlineKeyboardButton.builder()
                        .text("🔙 Меню").callbackData("back_menu").build()));

                sendMessage(chatId, sb.toString(),
                        InlineKeyboardMarkup.builder().keyboard(buttons).build());
                return;
            }

            else if ("admin".equals(role) || "operator".equals(role)) {
                // ✅ АДМИНЫ/ОПЕРАТОРЫ - ВСЕ заявки + КНОПКИ
                try (PreparedStatement psCount = conn.prepareStatement("SELECT COUNT(*) as total FROM requests")) {

                    ResultSet rsCount = psCount.executeQuery();
                    rsCount.next();
                    int totalRequests = rsCount.getInt("total");
                    int totalPages = (totalRequests + 4) / 5;

                    PreparedStatement ps = conn.prepareStatement("""
            SELECT r.id, r.address, r.phone, r.client_name, 
                   t.name as tariff_name, rt.name as type_name, rs.name as status_name,
                   r.status_id, r.type_id,
                   u.name as installer_name, r.created_at
            FROM requests r 
            JOIN tariffs t ON r.tariff_id = t.id 
            JOIN request_types rt ON r.type_id = rt.id
            JOIN request_statuses rs ON r.status_id = rs.id
            LEFT JOIN users u ON r.installer_id = u.id
            ORDER BY r.status_id ASC, r.created_at DESC 
            LIMIT 5 OFFSET 0
            """);

                    ResultSet rs = ps.executeQuery();

                    // ✅ ТОЧНО как в showRequestsPage!
                    showRequestsPage(chatId, rs, 0, totalPages, role);
                    return;

                } catch (SQLException e) {
                    sendText(chatId, "❌ Ошибка");
                }
            } else {
                // ✅ КЛИЕНТЫ - по client_id через users → clients → requests
                PreparedStatement ps = conn.prepareStatement("""
        SELECT r.id, r.address, r.phone, r.client_name, r.status_id, r.created_at,
               rt.name as type_name, t.name as tariff_name,
               rs.name as status_name, u.name as installer_name
        FROM requests r 
        JOIN tariffs t ON r.tariff_id = t.id 
        JOIN request_types rt ON r.type_id = rt.id
        JOIN request_statuses rs ON r.status_id = rs.id
        LEFT JOIN users u ON r.installer_id = u.id
        WHERE r.client_id = (
            SELECT c.user_id FROM clients c 
            JOIN users u2 ON c.user_id = u2.id 
            WHERE u2.telegram_id = ?
        )
        ORDER BY r.created_at DESC 
        LIMIT 10
    """);
                ps.setLong(1, chatId);
                ResultSet rsRequests = ps.executeQuery();

                StringBuilder sb = new StringBuilder("📋 Мои заявки:\n\n");
                List<List<InlineKeyboardButton>> buttons = new ArrayList<>();
                boolean hasRequests = false;

                while (rsRequests.next()) {
                    hasRequests = true;
                    int reqId = rsRequests.getInt("id");
                    String typeName = rsRequests.getString("type_name");
                    String address = rsRequests.getString("address");
                    String statusName = rsRequests.getString("status_name");


                    sb.append("🆔 #").append(reqId).append(" | ").append(typeName).append("\n")
                            .append("🏠 ").append(address).append("\n")
                            .append("📊 ").append(statusName).append("\n");
                    sb.append("\n");

                    // ✅ Кнопки для клиента (только просмотр)
                    buttons.add(List.of(
                            InlineKeyboardButton.builder()
                                    .text("👁️ Подробнее #" + reqId)
                                    .callbackData("view_" + reqId)
                                    .build()
                    ));
                }

                if (!hasRequests) {
                    sb.append("📭 У вас пока нет заявок\n\n➕ Создайте первую!");
                }

                buttons.add(List.of(
                        InlineKeyboardButton.builder()
                                .text("➕ Новая заявка")
                                .callbackData("new_request")
                                .build(),
                        InlineKeyboardButton.builder()
                                .text("🔙 Меню")
                                .callbackData("back_menu")
                                .build()
                ));

                sendMessage(chatId, sb.toString(),
                        InlineKeyboardMarkup.builder().keyboard(buttons).build());
            }

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void showStats(long chatId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT 
                 COUNT(*) as total,
                 SUM(CASE WHEN status_id=1 THEN 1 ELSE 0 END) as new_count,
                 SUM(CASE WHEN status_id=2 THEN 1 ELSE 0 END) as moderated,
                 SUM(CASE WHEN status_id=3 THEN 1 ELSE 0 END) as assigned,
                 SUM(CASE WHEN status_id=4 THEN 1 ELSE 0 END) as completed
             FROM requests""")) {

            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                sendText(chatId, String.format("""
                📊 СТАТИСТИКА ЗАЯВОК:
                Всего: %d
                Новые: %d
                Модерация: %d  
                Назначены: %d
                Завершены: %d
                """,
                        rs.getInt("total"), rs.getInt("new_count"), rs.getInt("moderated"),
                        rs.getInt("assigned"), rs.getInt("completed")));
            }
        } catch (SQLException e) {
            sendText(chatId, "Ошибка статистики");
        }
    }

    private void showRequestDetails(long chatId, String requestIdStr) {
        int requestId;
        try {
            requestId = Integer.parseInt(requestIdStr);
        } catch (NumberFormatException e) {
            sendText(chatId, "❌ Неверный ID заявки");
            return;
        }

        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT r.*, t.name as tariff_name, rt.name as type_name, s.name as status_name,
                    u.name as installer_name, c.organization
             FROM requests r 
             LEFT JOIN tariffs t ON r.tariff_id=t.id
             LEFT JOIN request_types rt ON r.type_id=rt.id
             LEFT JOIN request_statuses s ON r.status_id=s.id
             LEFT JOIN users u ON r.installer_id=u.id
             LEFT JOIN clients c ON r.client_id=c.user_id
             WHERE r.id=?""")) {

            ps.setInt(1, requestId);
            ResultSet rs = ps.executeQuery();

            if (rs.next()) {
                String role = getUserRole(chatId);
                StringBuilder sb = new StringBuilder("🔧 Заявка #").append(requestId).append("\n\n");
                sb.append("👤 ").append(rs.getString("client_name")).append("\n")
                        .append("📱 ").append(rs.getString("phone")).append("\n")
                        .append("🏠 ").append(rs.getString("address")).append("\n")
                        .append("📡 ").append(rs.getString("tariff_name")).append("\n")
                        .append("📋 ").append(rs.getString("type_name")).append("\n");

                if (rs.getString("organization") != null) {
                    sb.append("🏢 ").append(rs.getString("organization")).append("\n");
                }

                String status = rs.getString("status_name");
                sb.append("📊 Статус: ").append(status).append("\n");
                if (!"client".equals(getUserRole(chatId)))
                if (rs.getLong("installer_id") > 0) {
                    sb.append("🔧 Монтажник: ").append(rs.getString("installer_name")).append("\n");
                }

                List<List<InlineKeyboardButton>> buttons = new ArrayList<>();
                String rolePermission = getUserRole(chatId);

                // Заменить проверку кнопок в showRequestDetails():
                if ("admin".equals(rolePermission) || "operator".equals(rolePermission)) {
                    if ("new".equals(status)) {
                        buttons.add(List.of(
                                InlineKeyboardButton.builder()
                                        .text("👨‍🔧 Назначить монтажника")
                                        .callbackData("assign_menu_" + requestId)
                                        .build()
                        ));
                    }
                }
                if ("admin".equals(rolePermission) || "installer".equals(rolePermission)) {
                    if ("assigned".equals(status)) {
                        // ✅ ПОЛУЧИТЬ type_id заявки для проверки лимита
                        try (PreparedStatement psType = conn.prepareStatement(
                                     "SELECT type_id FROM requests WHERE id = ?")) {

                            psType.setInt(1, requestId);
                            ResultSet rsType = psType.executeQuery();
                            if (rsType.next()) {
                                int typeId = rsType.getInt("type_id");
                                long installerChatId = chatId; // текущий пользователь

                                if (canInstallerCompleteRequest(installerChatId, typeId)) {
                                    buttons.add(List.of(
                                            InlineKeyboardButton.builder()
                                                    .text("✅ Завершено")
                                                    .callbackData("complete_" + requestId)
                                                    .build()
                                    ));
                                } else {
                                    // Показать кнопку с предупреждением
                                    buttons.add(List.of(
                                            InlineKeyboardButton.builder()
                                                    .text("⏳ Лимит заявок не достигнут!")
                                                    .callbackData("limit_reached")
                                                    .build()
                                    ));
                                }
                            }
                        } catch (SQLException e) {
                            // fallback - показать обычную кнопку
                            buttons.add(List.of(
                                    InlineKeyboardButton.builder()
                                            .text("✅ Завершено")
                                            .callbackData("complete_" + requestId)
                                            .build()
                            ));
                        }
                    }
                }



                buttons.add(List.of(
                        InlineKeyboardButton.builder().text("🔙 Назад").callbackData("back").build()
                ));

                sendMessage(chatId, sb.toString(), InlineKeyboardMarkup.builder().keyboard(buttons).build());
            } else {
                sendText(chatId, "❌ Заявка не найдена");
            }

        } catch (SQLException e) {
            sendText(chatId, "Ошибка загрузки заявки");
        }
    }

    private void showRequestsPage(long chatId, ResultSet rs, int page, int totalPages, String viewType) throws SQLException {
        StringBuilder sb = new StringBuilder("📋 Страница " + (page + 1) + " из " + totalPages + "\n\n");
        List<List<InlineKeyboardButton>> buttons = new ArrayList<>();

        int count = 0;
        while (rs.next() && count < 5) {
            int id = rs.getInt("id");
            int statusId = rs.getInt("status_id");
            int typeId = rs.getInt("type_id");

            String statusEmoji = switch (statusId) {
                case 1 -> "⏳"; case 2 -> "🔍"; case 3 -> "🔧"; case 4 -> "✅"; default -> "❓";
            };
            String typeEmoji = switch (typeId) {
                case 1 -> "🏠"; case 2 -> "🏢"; case 3 -> "🏢"; default -> "📋";
            };

            sb.append(statusEmoji).append(" #").append(id).append(" ")
                    .append(typeEmoji).append(" ").append(rs.getString("type_name")).append("\n")
                    .append("👤 ").append(rs.getString("client_name")).append("\n")
                    .append("📍 ").append(rs.getString("address")).append("\n");

            if (rs.getString("installer_name") != null) {
                sb.append("👨‍🔧 ").append(rs.getString("installer_name")).append("\n");
            }
            sb.append("\n");

            // ✅ ДОБАВИТЬ КНОПКИ РЕДАКТИРОВАНИЯ
            List<InlineKeyboardButton> row = new ArrayList<>();
            row.add(InlineKeyboardButton.builder()
                    .text(statusEmoji + " #" + id)
                    .callbackData("view_" + id)
                    .build());

            // ✅ КНОПКИ ТОЛЬКО для незавершенных заявок (status_id < 4)
            if (statusId < 4) {
                row.add(InlineKeyboardButton.builder()
                        .text("✏️ Изменить")
                        .callbackData("edit_" + id)
                        .build());
                row.add(InlineKeyboardButton.builder()
                        .text("🗑 Удалить")
                        .callbackData("delete_" + id)
                        .build());
            }

            buttons.add(row);
            count++;
        }

        // ✅ КНОПКИ ПАГИНАЦИИ (оставить как было)
        List<InlineKeyboardButton> navRow = new ArrayList<>();
        if (page > 0) {
            navRow.add(InlineKeyboardButton.builder()
                    .text("‹ Пред." + page)
                    .callbackData("page_" + (page - 1))
                    .build());
        }
        navRow.add(InlineKeyboardButton.builder()
                .text((page + 1) + "/" + totalPages)
                .callbackData("page_" + page)
                .build());
        if (page < totalPages - 1) {
            navRow.add(InlineKeyboardButton.builder()
                    .text((page + 2) + "› След.")
                    .callbackData("page_" + (page + 1))
                    .build());
        }
        buttons.add(navRow);

        // ✅ ДОБАВИТЬ кнопку "➕ Новая заявка"
        buttons.add(List.of(
                InlineKeyboardButton.builder().text("➕ Новая").callbackData("new_request").build(),
                InlineKeyboardButton.builder().text("🔙 Главное меню").callbackData("back_menu").build()
        ));

        sendMessage(chatId, sb.toString(),
                InlineKeyboardMarkup.builder().keyboard(buttons).build());
    }

    private void showAssignMenu(long chatId, int requestId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT u.name, u.id, i.telegram_tag, i.request_type_id, rt.name as type_name
             FROM users u 
             JOIN installers i ON u.id = i.user_id
             JOIN request_types rt ON i.request_type_id = rt.id
             WHERE i.request_type_id = (SELECT type_id FROM requests WHERE id = ?)""")) {

            ps.setInt(1, requestId);
            ResultSet rs = ps.executeQuery();

            System.out.println("DEBUG: Поиск монтажников для заявки #" + requestId);

            StringBuilder sb = new StringBuilder("👨‍🔧 Доступные монтажники для заявки #" + requestId + ":\n\n");
            List<List<InlineKeyboardButton>> buttons = new ArrayList<>();

            int count = 0;
            while (rs.next()) {
                String name = rs.getString("name");
                String tag = rs.getString("telegram_tag").replace("@", "");  // petrov_install

                sb.append("👤 ").append(name).append(" (@" + tag + ")\n");
                buttons.add(List.of(
                        InlineKeyboardButton.builder()
                                .text(name)
                                .callbackData("assign_" + requestId + "_" + tag)  // assign_1_petrov_install
                                .build()
                ));
            }


            if (count == 0) {
                sb.append("❌ Нет доступных монтажников для этого типа заявки");
                System.out.println("Монтажников НЕ НАЙДЕНО");
            }

            buttons.add(List.of(
                    InlineKeyboardButton.builder().text("🔙 Назад").callbackData("back").build()
            ));

            sendMessage(chatId, sb.toString(),
                    InlineKeyboardMarkup.builder().keyboard(buttons).build());

        } catch (SQLException e) {
            System.out.println("ОШИБКА showAssignMenu: " + e.getMessage());
            sendText(chatId, "Ошибка загрузки монтажников");
        }
    }

    private void getInstallerTag(long chatId, long telegramId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT i.telegram_tag, u.username 
             FROM installers i 
             JOIN users u ON i.user_id = u.id 
             WHERE u.telegram_id = ?
         """)) {

            ps.setLong(1, telegramId);
            ResultSet rs = ps.executeQuery();

            if (rs.next()) {
                String tag = rs.getString("telegram_tag");
                String username = rs.getString("username");

                sendText(chatId, String.format(
                        "✅ ID %d → @%s\n👤 Username: %s",
                        telegramId, tag != null ? tag : "НЕТ", username != null ? username : "НЕТ"
                ));
            } else {
                // Проверяем всех пользователей (если не монтажник)
                try (PreparedStatement psUsers = conn.prepareStatement(
                        "SELECT username, role FROM users WHERE telegram_id = ?")) {

                    psUsers.setLong(1, telegramId);
                    ResultSet rsUsers = psUsers.executeQuery();

                    if (rsUsers.next()) {
                        sendText(chatId, String.format(
                                "ℹ️ ID %d существует\n👤 Username: %s\n🆔 Роль: %s\n❌ НЕ монтажник",
                                telegramId,
                                rsUsers.getString("username") != null ? rsUsers.getString("username") : "НЕТ",
                                rsUsers.getString("role")
                        ));
                    } else {
                        sendText(chatId, "❌ Пользователь ID " + telegramId + " не найден");
                    }
                }
            }

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка БД: " + e.getMessage());
        }
    }

    private String generateInstallerTag(String name) {
        // Берем первые буквы имени + фамилии
        String[] parts = name.trim().split("\\s+");
        if (parts.length == 0) return "@user_install";

        String firstName = parts[0].toLowerCase().replaceAll("[^a-zа-яё]", "");
        String lastName = parts.length > 1 ? parts[parts.length-1].toLowerCase().replaceAll("[^a-zа-яё]", "") : "";

        String tag = firstName;
        if (!lastName.isEmpty()) {
            tag += lastName.substring(0, Math.min(3, lastName.length()));
        }
        tag += "_install";

        return "@" + tag;
    }

    private void resetDailyInstallerLimits() {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             UPDATE requests 
             SET daily_counted = 0  -- сбрасываем флаг подсчета для лимита
             WHERE status_id = 4  -- завершенные
             AND created_at < DATE_SUB(NOW(), INTERVAL 1 DAY)
             """)) {

            // ✅ ДОБАВИТЬ КОЛОНКУ в initDatabase():
            // ALTER TABLE requests ADD COLUMN daily_counted TINYINT DEFAULT 1;

            int updated = ps.executeUpdate();
            System.out.println("✅ Сброшено " + updated + " завершенных заявок из дневного подсчета");

        } catch (SQLException e) {
            System.out.println("❌ Ошибка сброса: " + e.getMessage());
        }
    }

    private boolean canInstallerCompleteRequest(long installerChatId, int requestTypeId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT COUNT(*) as count 
             FROM requests 
             WHERE installer_id = (SELECT id FROM users WHERE telegram_id = ?)
             AND status_id = 3 
             AND type_id = ?
             AND date(created_at) = date('now')
             """)) {

            ps.setLong(1, installerChatId);
            ps.setInt(2, requestTypeId);
            ResultSet rs = ps.executeQuery();
            rs.next();
            int count = rs.getInt("count");

            int minReq = switch (requestTypeId) {
                case 1 -> 2; case 2 -> 4; case 3 -> 3; default -> 0;
            };

            System.out.println("🔍 ЛИМИТ: " + installerChatId + " тип=" + requestTypeId +
                    " count=" + count + "/" + minReq);
            return count >= minReq;

        } catch (SQLException e) {
            System.out.println("❌ Лимит ошибка: " + e.getMessage());
            return false;
        }
    }

    private int getMinRequired(int requestTypeId) {
        return switch (requestTypeId) {
            case 1 -> 2;  // Дома
            case 2 -> 4;  // Квартиры
            case 3 -> 3;  // Организации
            default -> 10;
        };
    }

    private void assignInstaller(long chatId, int requestId, String installerTag) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            conn.setAutoCommit(false);

            System.out.println("DEBUG: Назначаем '" + installerTag + "' на заявку #" + requestId);

            // Ищем по БЕЗ @ (petrov_install)
            PreparedStatement psInstaller = conn.prepareStatement(
                    "SELECT u.id FROM users u JOIN installers i ON u.id=i.user_id " +
                            "WHERE REPLACE(i.telegram_tag, '@', '') = ?");
            psInstaller.setString(1, installerTag);  // petrov_install

            ResultSet rsInstaller = psInstaller.executeQuery();

            if (rsInstaller.next()) {
                long installerId = rsInstaller.getLong("id");

                PreparedStatement psUpdate = conn.prepareStatement(
                        "UPDATE requests SET installer_id=?, status_id=3, updated_at=CURRENT_TIMESTAMP WHERE id=?");
                psUpdate.setLong(1, installerId);
                psUpdate.setInt(2, requestId);
                psUpdate.executeUpdate();

                conn.commit();
                sendText(chatId, "✅ Монтажник @" + installerTag + " назначен!");
                notifyInstaller(installerId, requestId);
            } else {
                System.out.println("DEBUG: '" + installerTag + "' НЕ НАЙДЕН в installers");
                sendText(chatId, "❌ Монтажник '" + installerTag + "' не найден");
            }
        } catch (SQLException e) {
            sendText(chatId, "Ошибка: " + e.getMessage());
        }
    }

    private void notifyInstaller(long installerId, int requestId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("SELECT telegram_id FROM users WHERE id=?")) {

            ps.setLong(1, installerId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                long chatId = rs.getLong("telegram_id");
                sendText(chatId, "🔧 Вам назначена заявка #" + requestId + "! /my_requests");
            }
        } catch (SQLException ignored) {}
    }

    private void saveInstallerTypes(long chatId, int userId, String types) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            // ✅ Предполагаем таблицу installer_types: user_id, type_1, type_2, type_3 (boolean)
            PreparedStatement ps = conn.prepareStatement("""
            UPDATE installer_types SET 
                type_1 = ?, type_2 = ?, type_3 = ? 
            WHERE user_id = ?
        """);

            // ✅ Парсим "1,2,3" → true/false для каждого типа
            boolean type1 = types.contains("1");
            boolean type2 = types.contains("2");
            boolean type3 = types.contains("3");

            ps.setBoolean(1, type1);
            ps.setBoolean(2, type2);
            ps.setBoolean(3, type3);
            ps.setInt(4, userId);

            int updated = ps.executeUpdate();

            if (updated == 0) {
                // ✅ Если нет записи - создаем новую
                ps = conn.prepareStatement("""
                INSERT INTO installer_types (user_id, type_1, type_2, type_3) 
                VALUES (?, ?, ?, ?)
            """);
                ps.setInt(1, userId);
                ps.setBoolean(2, type1);
                ps.setBoolean(3, type2);
                ps.setBoolean(4, type3);
                ps.executeUpdate();
            }

            sendText(chatId, "✅ Типы работ сохранены: " + types);

            // ✅ Сбросить статусы заявок этого монтажника
            resetInstallerRequests(userId);

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка сохранения типов работ");
        }
        tempData.remove(chatId);
        userStates.remove(chatId);
        showAllUsers(chatId, 0);
    }

    private void resetInstallerRequests(int installerId) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            PreparedStatement ps = conn.prepareStatement("""
            UPDATE requests SET status_id = 2 WHERE installer_id = ? AND status_id = 3
        """);
            ps.setInt(1, installerId);
            int updated = ps.executeUpdate();
            System.out.println("🔄 Сброшено заявок монтажника #" + installerId + ": " + updated);
        } catch (SQLException e) {
            System.err.println("❌ Ошибка сброса заявок: " + e.getMessage());
        }
    }

    private void startNewRequest(long chatId) {
        userStates.put(chatId, State.NEW_REQUEST_PHONE);
        tempData.put(chatId, "");
        sendText(chatId, "📞 Новая заявка. Телефон клиента:");
    }

    private void saveNewRequest(long chatId) {
        String data = tempData.get(chatId);
        String role = getUserRole(chatId);

        // Только консольный DEBUG (не в бот)
        System.out.println("🔍 SAVE DEBUG - Роль: " + role + " | Данные: " + data);

        Map<String, String> requestData = parseRequestData(data);

        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            conn.setAutoCommit(false);

            // Получить client_id
            long clientId = getOrCreateClientByTelegram(conn, chatId);

            // Сохранить заявку
            PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO requests (client_id, tariff_id, type_id, status_id, address, phone, client_name, comment)
            VALUES (?, ?, ?, 1, ?, ?, ?, ?)
            """);

            ps.setLong(1, clientId);
            ps.setInt(2, Integer.parseInt(requestData.getOrDefault("tariff_id", "1")));
            ps.setInt(3, Integer.parseInt(requestData.getOrDefault("type_id", "1")));
            ps.setString(4, requestData.get("address"));
            ps.setString(5, requestData.get("phone"));
            ps.setString(6, requestData.get("name"));
            ps.setString(7, requestData.getOrDefault("comment", ""));

            ps.executeUpdate();
            conn.commit();

            // ✅ ЧИСТОЕ сообщение + кнопка меню
            List<List<InlineKeyboardButton>> buttons = List.of(
                    List.of(InlineKeyboardButton.builder()
                            .text("🔙 В меню")
                            .callbackData("back_menu")
                            .build())
            );

            sendMessage(chatId, "✅ Заявка успешно создана!",
                    InlineKeyboardMarkup.builder().keyboard(buttons).build());

        } catch (Exception e) {
            System.err.println("❌ SAVE ошибка: " + e.getMessage());
            sendText(chatId, "❌ Ошибка сохранения заявки");
        }

        clearUserState(chatId);
    }

    private String formatRequestShort(ResultSet rs) throws SQLException {
        return String.format("🆔 #%d | %s | %s | %s",
                rs.getInt("id"),
                rs.getString("client_name"),
                rs.getString("phone"),
                rs.getString("address"));
    }

    private void completeRequest(long chatId, int requestId) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            conn.setAutoCommit(false);

            // 1. ✅ Проверяем заявку и получаем данные
            PreparedStatement psCheck = conn.prepareStatement("""
            SELECT r.type_id, u.telegram_id 
            FROM requests r JOIN users u ON r.installer_id = u.id 
            WHERE r.id = ? AND r.status_id = 3
        """);
            psCheck.setInt(1, requestId);
            ResultSet rs = psCheck.executeQuery();

            if (rs.next()) {
                long installerChatId = rs.getLong("telegram_id");
                int typeId = rs.getInt("type_id");

                // 2. ✅ ПРОВЕРЯЕМ ЛИМИТ ПО ТОЙ ЖЕ ЛОГИКЕ монтажника
                // Считаем ВСЕ активные (status_id < 5), НЕ только status_id = 3!
                try (PreparedStatement psLimit = conn.prepareStatement("""
                SELECT COUNT(*) as total_active 
                FROM requests 
                WHERE installer_id = (SELECT id FROM users WHERE telegram_id = ?) 
                AND type_id = ? 
                AND status_id < 5  -- ✅ ВСЕ активные!
                AND date(created_at) = date('now')
            """)) {

                    psLimit.setLong(1, installerChatId);
                    psLimit.setInt(2, typeId);
                    ResultSet rsLimit = psLimit.executeQuery();
                    rsLimit.next();
                    int totalActive = rsLimit.getInt("total_active");

                    int minReq = switch (typeId) {
                        case 1 -> 2; case 2 -> 4; case 3 -> 3; default -> 0;
                    };

                    System.out.println("🔍 ПРОВЕРКА ЛИМИТА: тип=" + typeId +
                            " total=" + totalActive + "/" + minReq);

                    if (totalActive >= minReq) {
                        // 3. ✅ Завершаем (status_id = 4 остается в подсчете!)
                        PreparedStatement psUpdate = conn.prepareStatement("""
                        UPDATE requests 
                        SET status_id = 4, updated_at = CURRENT_TIMESTAMP, daily_counted = 1
                        WHERE id = ? AND status_id = 3
                    """);
                        psUpdate.setInt(1, requestId);
                        int updated = psUpdate.executeUpdate();

                        conn.commit();
                        if (updated > 0) {
                            sendText(chatId, String.format(
                                    "✅ Заявка #%d завершена!\nТип %d: %d/%d ✅",
                                    requestId, typeId, totalActive, minReq
                            ));
                        }
                    } else {
                        conn.rollback();
                        sendText(chatId, String.format(
                                "❌ Тип %d: нужно %d, есть %d", typeId, minReq, totalActive
                        ));
                    }
                }
            } else {
                conn.rollback();
                sendText(chatId, "❌ Заявка не найдена или уже обработана");
            }
        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка завершения");
        }
    }

    private void searchRequests(long chatId, String query) {
        try (Connection conn = DriverManager.getConnection(DB_URL)) {
            String q = "%" + query.trim() + "%";

            // ✅ Ищем по телефону/имени/адресу И Telegram ID
            PreparedStatement ps = conn.prepareStatement("""
            SELECT DISTINCT r.id, r.client_name, r.phone, r.address, r.created_at,
                   u.telegram_id
            FROM requests r
            LEFT JOIN users u ON r.client_id = u.id
            WHERE r.phone LIKE ? 
               OR r.client_name LIKE ? 
               OR r.address LIKE ?
               OR u.telegram_id LIKE ?
            ORDER BY r.created_at DESC 
            LIMIT 10
        """);

            ps.setString(1, q);  // phone
            ps.setString(2, q);  // client_name
            ps.setString(3, q);  // address
            ps.setString(4, q);  // telegram_id

            ResultSet rs = ps.executeQuery();
            StringBuilder sb = new StringBuilder("🔍 '" + query + "':\n\n");
            int count = 0;

            while (rs.next()) {
                count++;
                int id = rs.getInt("id");
                String clientName = rs.getString("client_name");
                String phone = rs.getString("phone");
                String address = rs.getString("address");
                long telegramId = rs.getLong("telegram_id");

                sb.append("🆔 #").append(id).append("\n")
                        .append("👤 ").append(clientName != null ? clientName : "N/A").append("\n")
                        .append("📱 ").append(phone != null ? phone : "-").append("\n")
                        .append("🏠 ").append(address).append("\n");

                if (telegramId > 0) {
                    sb.append("🆔 TG: ").append(telegramId).append("\n");
                }
                sb.append("\n");
            }

            if (count == 0) {
                sb.append("❌ Ничего не найдено");
            } else {
                sb.append("✅ Найдено: ").append(count);
            }

            sendText(chatId, sb.toString());

        } catch (SQLException e) {
            System.err.println("❌ Поиск SQL: " + e.getMessage());
            sendText(chatId, "❌ Ошибка поиска");
        }
    }

    private void confirmDeleteRequest(long chatId, int requestId) {
        List<List<InlineKeyboardButton>> buttons = List.of(
                List.of(InlineKeyboardButton.builder()
                        .text("🗑 УДАЛИТЬ заявку #" + requestId)
                        .callbackData("deleteconfirm_" + requestId)
                        .build()),
                List.of(InlineKeyboardButton.builder()
                        .text("❌ Отмена")
                        .callbackData("my_requests")
                        .build())
        );

        sendMessage(chatId, "⚠️ Удалить заявку #" + requestId + "?\nЭто действие нельзя отменить!",
                InlineKeyboardMarkup.builder().keyboard(buttons).build());
    }

    private void updateRequest(long chatId) {
        Map<String, String> data = parseRequestData(tempData.get(chatId));
        int requestId = Integer.parseInt(data.get("edit_id"));

        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             UPDATE requests SET type_id=?, tariff_id=?, address=?, comment=?
             WHERE id=?
             """)) {

            ps.setInt(1, Integer.parseInt(data.get("type_id")));
            ps.setInt(2, Integer.parseInt(data.get("tariff_id")));
            ps.setString(3, data.get("address"));
            ps.setString(4, data.getOrDefault("comment", ""));
            ps.setInt(5, requestId);

            int updated = ps.executeUpdate();
            if (updated > 0) {
                sendText(chatId, "✅ Заявка #" + requestId + " обновлена!");
            }
            showMyRequests(chatId);

        } catch (Exception e) {
            sendText(chatId, "❌ Ошибка обновления");
        }
        clearUserState(chatId);
    }

    private void deleteRequest(long chatId, int requestId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("DELETE FROM requests WHERE id = ?")) {

            ps.setInt(1, requestId);
            int deleted = ps.executeUpdate();

            if (deleted > 0) {
                sendText(chatId, "✅ Заявка #" + requestId + " удалена!");
            } else {
                sendText(chatId, "❌ Заявка не найдена");
            }
            showMyRequests(chatId);

        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка удаления");
        }
    }

    private void editRequest(long chatId, int requestId) {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement ps = conn.prepareStatement("""
             SELECT r.*, rt.name as type_name, t.name as tariff_name
             FROM requests r 
             JOIN request_types rt ON r.type_id=rt.id
             JOIN tariffs t ON r.tariff_id=t.id
             WHERE r.id = ?
             """)) {

            ps.setInt(1, requestId);
            ResultSet rs = ps.executeQuery();

            if (rs.next()) {
                tempData.put(chatId, "edit_id=" + requestId +
                        ",type_id=" + rs.getInt("type_id") +
                        ",tariff_id=" + rs.getInt("tariff_id") +
                        ",address=" + rs.getString("address"));

                sendInlineMenu(chatId,
                        "✏️ Редактировать заявку #" + requestId + ":\n" + formatRequestShort(rs),
                        List.of("edit_type-or-tariff", "edit_address", "edit_save", "edit_cancel"));
            }
        } catch (SQLException e) {
            sendText(chatId, "❌ Ошибка загрузки заявки");
        }
    }

    private Map<String, String> parseRequestData(String data) {
        Map<String, String> result = new HashMap<>();
        if (data == null || data.isEmpty()) {
            return result;
        }

        for (String part : data.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2) {
                result.put(kv[0].trim(), kv[1].trim());
            }
        }
        return result;
    }
    // ====== УТИЛИТЫ ======
    private void sendText(long chatId, String text) {
        safeExecute(SendMessage.builder().chatId(chatId).text(text).build());
    }

    private void sendMessage(long chatId, String text, InlineKeyboardMarkup markup) {
        safeExecute(SendMessage.builder().chatId(chatId).text(text).replyMarkup(markup).build());
    }

    private void sendInlineMenu(long chatId, String text, List<String> callbacks) {
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();

        // Группируем кнопки по 2 в ряд
        for (int i = 0; i < callbacks.size(); i += 2) {
            List<InlineKeyboardButton> row = new ArrayList<>();
            row.add(InlineKeyboardButton.builder()
                    .text(callbacks.get(i).replaceAll("_", " ").replace("role ", "").replace("type ", ""))
                    .callbackData(callbacks.get(i))
                    .build());

            if (i + 1 < callbacks.size()) {
                row.add(InlineKeyboardButton.builder()
                        .text(callbacks.get(i + 1).replaceAll("_", " ").replace("role ", "").replace("type ", ""))
                        .callbackData(callbacks.get(i + 1))
                        .build());
            }
            rows.add(row);
        }

        InlineKeyboardMarkup markup = InlineKeyboardMarkup.builder().keyboard(rows).build();
        safeExecute(SendMessage.builder().chatId(chatId).text(text).replyMarkup(markup).build());
    }


    private void safeExecute(SendMessage message) {
        try {
            execute(message);
        } catch (TelegramApiException e) {
            e.printStackTrace();
        }
    }
}
