import java.io.FileInputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Properties;
import java.util.Scanner;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Supprime ou renomme des bouquets (packages) KBART dans la base Bacon.
 *
 * Un bouquet est identifié par (fournisseur, nom du package, date) dans PROVIDER_PACKAGE ;
 * ses lignes, dans LIGNE_KBART, le désignent par les trois mêmes valeurs.
 * Chaque action touche les deux tables dans une seule transaction : soit tout est fait,
 * soit rien, ce qui évite les lignes sans bouquet et les bouquets sans lignes (SOA-388).
 *
 * Schéma (base de test, 18/12/2026) : LIGNE_KBART.ID_PROVIDER_PACKAGE est une FK vers
 * PROVIDER_PACKAGE avec ON DELETE CASCADE, mais elle peut être NULL : on supprime donc aussi
 * explicitement les lignes par le triplet (package, date, fournisseur), unique dans PROVIDER_PACKAGE.
 * Les dates sont passées avec CAST(? AS DATE) pour que la colonne DATE ne soit pas convertie
 * (sinon Oracle n'utilise plus l'index de LIGNE_KBART, qui a plus de 350 millions de lignes).
 */
public class EffacerPackage {

    private static final Logger LOG = LogManager.getLogger(EffacerPackage.class);
    private static final String CONFIG_FILE = "config.properties";

    // Lignes d'une date de bouquet, et le bouquet lui-même
    private static final String SQL_DEL_LIGNES_DATE =
            "DELETE FROM ligne_kbart WHERE provider_package_idt_provider = ? "
            + "AND provider_package_package = ? AND provider_package_date_p = CAST(? AS DATE)";
    private static final String SQL_DEL_BOUQUET_DATE =
            "DELETE FROM provider_package WHERE provider_idt_provider = ? AND package = ? AND date_p = CAST(? AS DATE)";
    // Toutes les dates d'un package (y compris les lignes déjà orphelines de ce package)
    private static final String SQL_DEL_LIGNES_PACKAGE =
            "DELETE FROM ligne_kbart WHERE provider_package_idt_provider = ? AND provider_package_package = ?";
    private static final String SQL_DEL_BOUQUETS_PACKAGE =
            "DELETE FROM provider_package WHERE provider_idt_provider = ? AND package = ?";
    // Lignes rattachées par ID_PROVIDER_PACKAGE à un bouquet, mais dont le triplet désigne un autre
    // bouquet (laissées par l'ancien renommage). La cascade de la FK les supprimerait avec ce bouquet.
    private static final String SQL_LIGNES_MAL_RATTACHEES =
            "SELECT l.provider_package_package, COUNT(*) FROM ligne_kbart l "
            + "JOIN provider_package p ON p.id_provider_package = l.id_provider_package "
            + "WHERE p.provider_idt_provider = ? AND p.package = ? %s"
            + "AND (l.provider_package_package <> p.package OR l.provider_package_date_p <> p.date_p "
            + "OR l.provider_package_idt_provider <> p.provider_idt_provider) "
            + "GROUP BY l.provider_package_package";
    private static final String SQL_ARCHIVE =
            "INSERT INTO provider_package_deleted (package, provider) VALUES (?, ?)";

    private final Scanner clavier = new Scanner(System.in);
    private String dbUrl;
    private String dbUser;
    private String dbPassword;

    /** Une ligne de PROVIDER_PACKAGE (une date d'un bouquet). */
    static final class Bouquet {
        final int providerId;
        final String provider;
        final String pkg;
        final Timestamp date;

        Bouquet(int providerId, String provider, String pkg, Timestamp date) {
            this.providerId = providerId;
            this.provider = provider;
            this.pkg = pkg;
            this.date = date;
        }

        String dateTexte() {
            return new SimpleDateFormat("yyyy-MM-dd").format(date);
        }

        @Override
        public String toString() {
            return provider + " " + pkg + " " + dateTexte();
        }
    }

    public static void main(String[] args) {
        new EffacerPackage().run();
    }

    private void run() {
        try {
            loadDatabaseConfig();
            String input = getUserInput(
                    "Entrez une valeur (exemple : GALLICA_GLOBAL_ALLJOURNALS ou GALLICA_GLOBAL_ALL%) : ");
            String[] parts = parseInput(input);
            String provider = parts[0];
            String motif = parts[1];

            List<Bouquet> bouquets = fetchPackages(provider, motif);
            if (bouquets.isEmpty()) {
                System.out.println("La requête ne renvoie aucun résultat.");
                return;
            }
            displayResults(bouquets);
            handleUserAction(bouquets);
        } catch (IllegalArgumentException e) {
            System.out.println("Erreur : " + e.getMessage());
        } catch (Exception e) {
            System.out.println("Erreur : " + e.getMessage());
            LOG.error("Erreur inattendue", e);
        }
    }

    private void loadDatabaseConfig() throws IOException {
        Properties prop = new Properties();
        try (FileInputStream f = new FileInputStream(CONFIG_FILE)) {
            prop.load(f);
        }
        dbUrl = prop.getProperty("DB_URL");
        dbUser = prop.getProperty("DB_USER");
        dbPassword = prop.getProperty("DB_PASSWORD");
        if (dbUrl == null || dbUser == null || dbPassword == null) {
            throw new IllegalArgumentException("DB_URL, DB_USER et DB_PASSWORD sont obligatoires dans " + CONFIG_FILE);
        }
        // Affiché pour savoir sur quelle base (test ou prod) on va écrire
        System.out.println("Base : " + dbUrl);
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(dbUrl, dbUser, dbPassword);
    }

    /**
     * "GALLICA_GLOBAL_ALLJOURNALS" -> fournisseur "GALLICA", package "GLOBAL_ALLJOURNALS".
     * Tout ce qui suit le premier "_" est le package, quel que soit son nombre de "_".
     */
    static String[] parseInput(String input) {
        int i = input.indexOf('_');
        if (i <= 0 || i == input.length() - 1) {
            throw new IllegalArgumentException(
                    "Format attendu : FOURNISSEUR_PACKAGE (exemple : GALLICA_GLOBAL_ALLJOURNALS).");
        }
        return new String[] {input.substring(0, i), input.substring(i + 1)};
    }

    /** Motif pour LIKE ... ESCAPE '\' : seul % est un joker, "_" garde son sens littéral. */
    static String motifLike(String motif) {
        return motif.replace("\\", "\\\\").replace("_", "\\_");
    }

    private List<Bouquet> fetchPackages(String provider, String motif) throws SQLException {
        boolean joker = motif.contains("%");
        String sql = "SELECT p.provider, p.idt_provider, pp.package, pp.date_p "
                + "FROM provider p JOIN provider_package pp ON p.idt_provider = pp.provider_idt_provider "
                + "WHERE p.provider = ? AND "
                + (joker ? "pp.package LIKE ? ESCAPE '\\'" : "pp.package = ?")
                + " ORDER BY pp.package, pp.date_p";

        List<Bouquet> bouquets = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement st = conn.prepareStatement(sql)) {
            st.setString(1, provider);
            st.setString(2, joker ? motifLike(motif) : motif);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    bouquets.add(new Bouquet(rs.getInt("idt_provider"), rs.getString("provider"),
                            rs.getString("package"), rs.getTimestamp("date_p")));
                }
            }
        }
        return bouquets;
    }

    private void displayResults(List<Bouquet> bouquets) {
        System.out.println("\n=== Résultats trouvés ===");
        for (int i = 0; i < bouquets.size(); i++) {
            System.out.println((i + 1) + " : " + bouquets.get(i));
        }
    }

    private void handleUserAction(List<Bouquet> bouquets) throws SQLException {
        String action = getUserInput(
                "\nEntrez une action (0 -> aucune, T -> toutes, M -> modification, ou numéro) : ").toUpperCase();
        switch (action) {
            case "":
            case "0":
                System.out.println("Aucune action effectuée.");
                break;
            case "T":
                deleteAll(bouquets);
                break;
            case "M":
                modifyPackage(bouquets);
                break;
            default:
                deleteSingle(bouquets, action);
        }
    }

    /** Packages distincts (fournisseur + nom) présents dans la liste, dans l'ordre d'affichage. */
    private static Map<String, Bouquet> packagesDistincts(List<Bouquet> bouquets) {
        Map<String, Bouquet> m = new LinkedHashMap<>();
        for (Bouquet b : bouquets) {
            m.putIfAbsent(b.providerId + "\u0000" + b.pkg, b);
        }
        return m;
    }

    private void deleteAll(List<Bouquet> bouquets) throws SQLException {
        Map<String, Bouquet> packages = packagesDistincts(bouquets);
        if (!confirmAction("Êtes-vous sûr de vouloir supprimer " + packages.size() + " package(s) ("
                + bouquets.size() + " date(s)) et toutes leurs lignes KBART ?")) {
            return;
        }
        try (Connection conn = connect()) {
            enTransaction(conn, () -> {
                for (Bouquet b : packages.values()) {
                    supprimerPackage(conn, b);
                }
            });
        }
    }

    private void deleteSingle(List<Bouquet> bouquets, String actionStr) throws SQLException {
        int index;
        try {
            index = Integer.parseInt(actionStr);
        } catch (NumberFormatException e) {
            System.out.println("Action inconnue : " + actionStr);
            return;
        }
        if (index < 1 || index > bouquets.size()) {
            System.out.println("Numéro invalide.");
            return;
        }
        Bouquet cible = bouquets.get(index - 1);

        int nbDates = 0;
        for (Bouquet b : bouquets) {
            if (b.providerId == cible.providerId && b.pkg.equals(cible.pkg)) {
                nbDates++;
            }
        }

        try (Connection conn = connect()) {
            if (nbDates == 1) {
                if (!confirmAction("C'est la seule date du package " + cible.pkg
                        + ". Le supprimer complètement, avec toutes ses lignes KBART ?")) {
                    return;
                }
                enTransaction(conn, () -> supprimerPackage(conn, cible));
            } else {
                if (!confirmAction("Supprimer le package " + cible.pkg + " du " + cible.dateTexte()
                        + " et ses lignes KBART ?")) {
                    return;
                }
                enTransaction(conn, () -> supprimerDate(conn, cible));
            }
        }
    }

    /** Une date d'un bouquet : ses lignes KBART puis la ligne PROVIDER_PACKAGE. */
    private void supprimerDate(Connection conn, Bouquet b) throws SQLException {
        verifierRattachement(conn, b, true);
        int lignes = executer(conn, SQL_DEL_LIGNES_DATE, b.providerId, b.pkg, b.date);
        int dates = executer(conn, SQL_DEL_BOUQUET_DATE, b.providerId, b.pkg, b.date);
        verifierUneLigne(dates, b);
        System.out.println("✓ " + b + " : " + lignes + " ligne(s) KBART et " + dates + " date de package supprimées.");
        LOG.info("Suppression date {} (provider id {}) sur {} : {} lignes KBART, {} provider_package",
                b, b.providerId, dbUrl, lignes, dates);
    }

    /** Tout un package : ses lignes KBART, toutes ses dates, puis archivage dans PROVIDER_PACKAGE_DELETED. */
    private void supprimerPackage(Connection conn, Bouquet b) throws SQLException {
        verifierRattachement(conn, b, false);
        int lignes = executer(conn, SQL_DEL_LIGNES_PACKAGE, b.providerId, b.pkg);
        int dates = executer(conn, SQL_DEL_BOUQUETS_PACKAGE, b.providerId, b.pkg);
        executer(conn, SQL_ARCHIVE, b.pkg, b.provider);
        System.out.println("✓ " + b.provider + " " + b.pkg + " : " + lignes + " ligne(s) KBART et "
                + dates + " date(s) de package supprimées, package archivé.");
        LOG.info("Suppression package {} {} (provider id {}) sur {} : {} lignes KBART, {} provider_package, archivé",
                b.provider, b.pkg, b.providerId, dbUrl, lignes, dates);
    }

    /**
     * Refuse la suppression si des lignes d'un autre bouquet pointent sur celui-ci par
     * ID_PROVIDER_PACKAGE : la cascade de la FK les effacerait sans qu'on l'ait demandé.
     * Utilise l'index de LIGNE_KBART sur ID_PROVIDER_PACKAGE.
     */
    private void verifierRattachement(Connection conn, Bouquet b, boolean uneDate) throws SQLException {
        String sql = String.format(SQL_LIGNES_MAL_RATTACHEES, uneDate ? "AND p.date_p = CAST(? AS DATE) " : "");
        StringBuilder detail = new StringBuilder();
        long total = 0;
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            st.setInt(1, b.providerId);
            st.setString(2, b.pkg);
            if (uneDate) {
                st.setTimestamp(3, b.date);
            }
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    total += rs.getLong(2);
                    detail.append(detail.length() > 0 ? ", " : "").append(rs.getString(1))
                          .append(" (").append(rs.getLong(2)).append(")");
                }
            }
        }
        if (total > 0) {
            LOG.warn("Suppression refusée pour {} sur {} : {} ligne(s) KBART d'autres bouquets rattachées par ID_PROVIDER_PACKAGE : {}",
                    uneDate ? b : b.provider + " " + b.pkg, dbUrl, total, detail);
            throw new IllegalStateException(total + " ligne(s) KBART d'un autre bouquet ([" + detail
                    + "]) pointent sur " + (uneDate ? b : b.provider + " " + b.pkg)
                    + " par ID_PROVIDER_PACKAGE et seraient effacées par la cascade. "
                    + "Corriger leur ID_PROVIDER_PACKAGE avant de supprimer");
        }
    }

    private void modifyPackage(List<Bouquet> bouquets) throws SQLException {
        Map<String, Bouquet> packages = packagesDistincts(bouquets);
        if (packages.size() > 1) {
            System.out.println("Erreur : il y a plusieurs packages différents. "
                    + "Vous ne pouvez modifier qu'un seul package à la fois.");
            return;
        }
        Bouquet b = bouquets.get(0);
        String ancien = b.pkg; // le vrai nom, même si l'utilisateur a saisi un motif avec %
        String nouveau = getUserInput("Entrez le nouveau nom du package : ");
        if (nouveau.isEmpty() || nouveau.equals(ancien) || nouveau.contains("%")) {
            System.out.println("Nom invalide, aucune modification.");
            return;
        }
        if (!confirmAction("Renommer " + b.provider + " " + ancien + " en " + nouveau + " ("
                + bouquets.size() + " date(s) et leurs lignes KBART) ?")) {
            return;
        }

        try (Connection conn = connect()) {
            enTransaction(conn, () -> {
                // Le nouveau nom ne doit pas exister à une même date : on créerait un doublon
                String sqlConflit = "SELECT COUNT(*) FROM provider_package n WHERE n.provider_idt_provider = ? "
                        + "AND n.package = ? AND n.date_p IN (SELECT o.date_p FROM provider_package o "
                        + "WHERE o.provider_idt_provider = ? AND o.package = ?)";
                try (PreparedStatement st = conn.prepareStatement(sqlConflit)) {
                    st.setInt(1, b.providerId);
                    st.setString(2, nouveau);
                    st.setInt(3, b.providerId);
                    st.setString(4, ancien);
                    try (ResultSet rs = st.executeQuery()) {
                        rs.next();
                        if (rs.getInt(1) > 0) {
                            throw new IllegalStateException("le package " + nouveau
                                    + " existe déjà à une même date : renommage impossible");
                        }
                    }
                }
                // Renommage sur place : les ID_PROVIDER_PACKAGE ne changent pas, donc les lignes KBART
                // restent rattachées à leur bouquet (l'ancienne version créait de nouveaux bouquets)
                int dates = executer(conn,
                        "UPDATE provider_package SET package = ? WHERE provider_idt_provider = ? AND package = ?",
                        nouveau, b.providerId, ancien);
                int lignes = executer(conn,
                        "UPDATE ligne_kbart SET provider_package_package = ? "
                        + "WHERE provider_package_idt_provider = ? AND provider_package_package = ?",
                        nouveau, b.providerId, ancien);
                System.out.println("✓ Package renommé de '" + ancien + "' en '" + nouveau + "' : "
                        + dates + " date(s), " + lignes + " ligne(s) KBART.");
                LOG.info("Renommage {} {} -> {} (provider id {}) sur {} : {} provider_package, {} lignes KBART",
                        b.provider, ancien, nouveau, b.providerId, dbUrl, dates, lignes);
            });
        }
    }

    @FunctionalInterface
    private interface Travail {
        void executer() throws SQLException;
    }

    /** Exécute le travail en une transaction : validé en entier, ou annulé en entier. */
    private void enTransaction(Connection conn, Travail travail) throws SQLException {
        conn.setAutoCommit(false);
        try {
            travail.executer();
            conn.commit();
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            System.out.println("Erreur : " + e.getMessage() + " -> rien n'a été modifié.");
            LOG.error("Annulation (rollback) sur {}", dbUrl, e);
        }
    }

    private static void verifierUneLigne(int n, Bouquet b) {
        if (n != 1) {
            throw new IllegalStateException(n + " ligne(s) PROVIDER_PACKAGE trouvée(s) pour " + b + " au lieu de 1");
        }
    }

    private static int executer(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                Object p = params[i];
                if (p instanceof Integer) {
                    st.setInt(i + 1, (Integer) p);
                } else if (p instanceof Timestamp) {
                    st.setTimestamp(i + 1, (Timestamp) p);
                } else {
                    st.setString(i + 1, (String) p);
                }
            }
            return st.executeUpdate();
        }
    }

    private String getUserInput(String prompt) {
        System.out.print(prompt);
        try {
            return clavier.nextLine().trim();
        } catch (NoSuchElementException e) {
            return ""; // fin de l'entrée (Ctrl+D) : équivaut à ne rien répondre
        }
    }

    private boolean confirmAction(String message) {
        boolean oui = getUserInput(message + " (oui/non) : ").equalsIgnoreCase("oui");
        if (!oui) {
            System.out.println("Annulé.");
        }
        return oui;
    }
}
