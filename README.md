# Glide Scoreboard
Times a player from a start line (Light Block 0) to the finish line (Light Block 15) and tracks a player's best scores as well as the map's top players and their times. Keeps ghost data for the record holder of the map.

Intended as a Bukkit Plugin for Minecraft 1.21.1

![Example](image.png)
![Example2](image2.png)

Acts as a timer by tracking the time it takes for a player to cross Light Block 0 as a start line, to Light Block 15 as a finish line!

When the player is in a world listed in the config.yml, it shows the player's top 5 scores, along with the top 5 scores for the world they are currently in. When racing, the scoreboard on the side also shows the player's current time when racing (if they are in a race).

### Requires:
- [LuckPerms](https://github.com/LuckPerms/LuckPerms)
  - This is needed to properly let players turn on or off ghost particles by giving them the ```glidescoreboard.showghostdata``` permission. If players don't want to see the ghost particles, simply remove this permission using commands. I did this on my minigame server by using the [ItemJoin plugin](https://github.com/RockinChaos/ItemJoin) to give players glass panes that changed their permission on the fly, no rejoining needed!
  - Also needed to control the new option, ```require_permission_for_public```. When set to ```true```, players need to have the ```glide.publicresults``` permission set to true for their scores to show in the Top 5 for each map and the lobby world. This can help cut down on cheated scores if you only give verified players the ```glide.publicresults``` permission. By default, however, it's set to ```false```.
- Not strictly necessary, but the [Multiverse Plugin](https://github.com/Multiverse/Multiverse-Core) is VERY helpful.
  - This plugin is used to add different worlds/maps and assign names to them.

### Usage:</br>

The following commands are available for this plugin:</br>
</br>
```/glidescoreboard add <worldname>```
- Must be run as OP
- Adds the world to the list of worlds that will track a player's times and Ghost Data

```/glidescoreboard remove <worldname>```
- Must be run as OP
- Removes the world from the list of worlds that will track a player's times and Ghost Data

```/glidescoreboard reload```
- Must be run as OP
- Reloads any changes made to config.yml

```/glidescoreboard stoprace <player>```
- Must be run as OP or Server Console
- Stops tracking the player. Good to use if the player wants to leave, although the Plugin does a good job detecting if the player leaves the world they are currently racing in.

### Example Config and Explanation:

Here is an example config we can look at:
```
worlds:
  - world
  - world_nether
  - world_the_end

lobby:
  - test

# Stop recording time after this many seconds. This stops players from constantly filling up memory with a race time. Default is 900, best not exceed 998 seconds
stop_timer: 900

# Similar to above, but after how many seconds to stop recording ghost data. This one takes up more memory, so best not make it too high as a lot of players may have potential to take up a lot of memory.
stop_ghost: 250

# How many past ghost data files to keep per world (not counting the current record).
# For example, 10 means ghostdata.yml (newest) + ghostdata1.yml through ghostdata10.yml (history).
max_ghost_history: 10

particle:
  fill: DOLPHIN
  race: WAX_ON
```
- First, it provides a list of worlds where the plugin is enabled. In this example, I have "glide_cavern" and "glide_temple".
- Next, you can specify which world is your "lobby". This creates a scoreboard that shows the top times for each world listed above, and the player who holds the record. If you don't want a lobby world, you can simply put ```lobby: []```
- ```require_permission_for_public``` is set to ```false``` by default. When enabled, it makes it so players can set personal records, but if the player doesn't have the ```glide.publicresults``` permission set to ```true```, the players records will NOT show up in the Top 5 for the map, or in the lobby world. This can help with cheaters if you set this option to ```true``` and only give verified players the ```glide.publicresults``` permission.
- The ```stop_timer:``` section puts a limit, in seconds, on how long a player can be racing before their time ends and the plugin stops tracking them. This is to prevent players from remaining idle and filling up memory.
- The ```stop_ghost:``` section is very similar to ```stop_timer:```, but stops collecting ghost data after this many seconds. Ghost data takes up much more memory than the regular timer, so that is why the default is 250 seconds.
- The ```max_ghost_history:``` is how many previous ghostdata files should be kept. The default is 10. Each new ghostdata will be called "ghostdata_{username}.yml" and older ghostdata files will have a number after the 'ghostdata' part, such as "ghostdata3_{username}.yml". After a new record is set, the ghostdata moves down the stack by changing the number so when alphabetically sorted, you can see the order of the ghostdata.
- This one is fun, the ```particle:``` for the ```fill:``` and ```race:```. This uses Minecraft's particle system to show the path the fastest racer took. Since it places a particle at the position of every tick the fastest racer took, when a player starts the race, it replaces each particle in the ```fill:``` with the ```race:``` particle, simulating the position of the fastest racer! The defaults work really well, but feel free to experiment.
- And finally, the list of players and their top 5 scores. This list can get REALLY long since each player for each world can have up to 5 scores. This is where the plugin gathers the data to see who holds records and if any records have been broken.

### NOTES:
-REMEMBER! Ghost data records the X, Y, and Z position of every racer every tick, up to the limit set in ```stop_ghost:```. This can become memory-intensive if there are enough players, so keep an eye on it! Saving the ghost data to a file isn't too bad, as it is only about 15-20kb per file of ghostdata.
- Times are taken by calculating the millisecond the plugin detects when the player has started (after rounding DOWN to the nearest tick (0.05 seconds)), and comparing it to the millisecond the plugin detects the player has finished the race (after rounding DOWN to the nearest tick (0.05 seconds)). This plugin can only be accurate down to the tick; thus, rounding is needed since the plugin grabs a time associated with milliseconds.
- When the player finishes a race, a custom Unicode character is shown. In my Glide maps, this is an image that is provided with a custom resource pack. It will also show the players' time, and if they got a new record or top 5, it will show a custom message!
- Ghost data is stored in a folder called "ghostdata" with subfolders for each world. The files are called "ghostdata{number}_{username}.yml". It simply lists the world the ghost data is in, along with a list containing the X, Y, and Z positions the player was in when they got the fastest record. This data is visualized. Ghost particles should appear if they are within 75 blocks of players, more than a standard particle. Any changes made to the files manually need to be reloaded in-game using the ```/glidescoreboard reload``` command.
- Map scores and records are stored in a folder called "highscores" and each map has its own .yml file containing all the player scores for that map. Each player has their top 5 records kept. Any changes made to the files manually need to be reloaded in-game using the ```/glidescoreboard reload``` command.
- The scoreboard refreshes every 2 ticks (0.1 seconds), so when players are racing, they can see their current time down to 1/10th of a second!

<br/>
<br/>
<br/>

Build Details:<br/>
Built using IntelliJ IDEA 2024.1.4 (Community Edition) with the Java 21.0.4 SDK and the Minecraft Development plugin. Intended for Minecraft 1.21.1

I don't plan on keeping this plugin updated for newer or previous versions of Minecraft. I might fix big bugs or things that bother me, but don't expect much. My forté is Python :P
If you want to update this plugin for older/newer versions and aren't great at coding, load this up in IntelliJ and copy and paste the Glidescoreboard.java source code into Claude.ai and ask it for help. It seems to do a pretty good job fixing small plugins like this.
