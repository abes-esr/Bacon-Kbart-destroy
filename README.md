# Bacon-Kbart-destroy
Effacer des lignes ou des fichiers Kabart en base de donnée

Compilation :
javac -cp .:log4j-api-2.24.1.jar:log4j-core-2.24.1.jar EffacerPackage.java

Utilisation :
./EffacerPackage.sh

La base visée est celle de config.properties (voir config.properties-exemple) ;
elle est affichée au lancement. Les actions sont journalisées dans logs/effacerPackage.log.

Actions :
- numéro : supprime une date du package et ses lignes KBART
  (si c'est la seule date, supprime le package entier et l'archive) ;
- T : supprime tous les packages affichés, toutes leurs dates et lignes KBART, et les archive ;
- M : renomme le package (une seule valeur de package possible), dates et lignes KBART.
Chaque action se fait dans une transaction : en cas d'erreur, rien n'est modifié.
Dans la saisie, seul % est un joker ; _ est un caractère normal.

Shéma du code :
![image](https://github.com/user-attachments/assets/7c402433-4d05-4502-b117-67299f119a84)
