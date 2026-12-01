package org.Cry_Legende.sHEasterBunny;

import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.util.Locale;

/** Son lu en config : « NOM [volume] [hauteur] », ancien nom (ENTITY_PLAYER_LEVELUP) ou clé (minecraft:entity.player.levelup). Vide ou « none » = muet. */
public record Son(Sound son, float volume, float hauteur) {

    public static Son lire(String texte) {
        return lire(texte, 1f, 1f);
    }

    /** Volume et hauteur donnés quand la config n'a que le nom du son. */
    public static Son lire(String texte, float volumeDefaut, float hauteurDefaut) {
        if (muet(texte)) {
            return null;
        }
        String[] parties = texte.trim().split("\s+");
        Sound son = sound(parties[0]);
        if (son == null) {
            return null;
        }
        float volume = parties.length > 1 ? nombre(parties[1], volumeDefaut) : volumeDefaut;
        float hauteur = parties.length > 2 ? nombre(parties[2], hauteurDefaut) : hauteurDefaut;
        return new Son(son, volume, hauteur);
    }

    /** Vide ou « none » : pas de son voulu. */
    public static boolean muet(String texte) {
        return texte == null || texte.isBlank() || texte.trim().equalsIgnoreCase("none");
    }

    private static float nombre(String texte, float defaut) {
        try {
            return Float.parseFloat(texte);
        } catch (NumberFormatException e) {
            return defaut;
        }
    }

    /** Ancien nom ou clé de registre ; null si inconnu (l'appelant le signale avec le nom de l'option). */
    public static Sound sound(String brut) {
        return NomsJeu.chercher(RegistryAccess.registryAccess().getRegistry(RegistryKey.SOUND_EVENT), brut, null, null, "son");
    }

    /** Son entendu par ce joueur seul. */
    public void jouer(Player joueur) {
        joueur.playSound(joueur.getLocation(), son, volume, hauteur);
    }

    /** Son du monde, entendu par ceux qui sont autour. */
    public void jouer(Location lieu) {
        lieu.getWorld().playSound(lieu, son, volume, hauteur);
    }
}
