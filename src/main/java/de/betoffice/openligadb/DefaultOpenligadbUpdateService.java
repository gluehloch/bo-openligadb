/*
 * ============================================================================
 * Project betoffice-openligadb Copyright (c) 2000-2026 by Andre Winkler. All
 * rights reserved.
 * ============================================================================
 * GNU GENERAL PUBLIC LICENSE TERMS AND CONDITIONS FOR COPYING, DISTRIBUTION AND
 * MODIFICATION
 *
 * This program is free software; you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation; either version 2 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU General Public License for more
 * details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program; if not, write to the Free Software Foundation, Inc., 59 Temple
 * Place, Suite 330, Boston, MA 02111-1307 USA
 */

package de.betoffice.openligadb;

import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import de.betoffice.openligadb.json.OLDBGoal;
import de.betoffice.openligadb.json.OLDBMatch;
import de.betoffice.storage.group.GroupTypeEnum;
import de.betoffice.storage.season.GoalDao;
import de.betoffice.storage.season.LocationDao;
import de.betoffice.storage.season.MatchDao;
import de.betoffice.storage.season.PlayerDao;
import de.betoffice.storage.season.RoundDao;
import de.betoffice.storage.season.SeasonDao;
import de.betoffice.storage.season.SeasonType;
import de.betoffice.storage.season.entity.GameEntity;
import de.betoffice.storage.season.entity.GameListEntity;
import de.betoffice.storage.season.entity.GoalEntity;
import de.betoffice.storage.season.entity.GroupEntity;
import de.betoffice.storage.season.entity.LocationEntity;
import de.betoffice.storage.season.entity.PlayerEntity;
import de.betoffice.storage.season.entity.SeasonEntity;
import de.betoffice.storage.team.TeamAliasDao;
import de.betoffice.storage.team.TeamDao;
import de.betoffice.storage.team.entity.TeamEntity;
import de.betoffice.storage.time.DateTimeProvider;
import de.betoffice.util.LoggerFactory;

/**
 * The default implementation of {@link OpenligadbUpdateService}.
 *
 * @author Andre Winkler
 */
@Service
public class DefaultOpenligadbUpdateService implements OpenligadbUpdateService {

    private static final Logger LOG = LoggerFactory.make();

    private static final Marker MARKER = MarkerFactory.getMarker("OpenligadbUpdateService");

    @Autowired
    private TeamDao teamDao;

    @Autowired
    private TeamAliasDao teamAliasDao;

    @Autowired
    private SeasonDao seasonDao;

    @Autowired
    private RoundDao roundDao;

    @Autowired
    private MatchDao matchDao;

    @Autowired
    private OpenligadbRoundFinder openligadbRoundFinder;

    @Autowired
    private OpenligadbToBetofficeBuilder openligadbToBetofficeBuilder;

    @Autowired
    private LocationDao locationDao;

    @Autowired
    private PlayerDao playerDao;

    @Autowired
    private GoalDao goalDao;

    @Autowired
    private LocationSynchronize locationSynchronize;

    @Autowired
    private PlayerSynchronize playerSynchronize;

    @Autowired
    private DateTimeProvider dateTimeProvider;

    // ------------------------------------------------------------------------

    @Override
    @Transactional
    public void updateRound(long seasonId, int roundIndex) {
        createOrUpdateRound(seasonId, roundIndex);
    }

    @Override
    @Transactional
    public void createOrUpdateRound(long seasonId, int roundIndex) {
        LOG.info(
                "Start the openligadb update service for season id=[{}] and roundIndex=[{}]",
                seasonId, roundIndex);

        if (roundIndex < 0) {
            String error = "Round index to small!";
            LOG.error(error);
            throw new IllegalArgumentException(error);
        }

        SeasonEntity season = seasonDao.findById(seasonId);
        if (season == null) {
            String error = String.format("No season defined for id=[%s]", seasonId);
            LOG.error(error);
            throw new IllegalArgumentException(error);
        }

        Optional<GameListEntity> roundAtIndex = roundDao.findRound(season, roundIndex);

        GameListEntity roundUnderWork = roundAtIndex.isPresent()
                ? roundAtIndex.get()
                : createRound(season, season.getGroups().stream().findFirst().orElseThrow());

        // The round is persisted. May be i need an update here.
        Result<OLDBMatch[], OpenligadbException> matches = openligadbRoundFinder.findMatches(
                season.getChampionshipConfiguration().getOpenligaLeagueShortcut(),
                season.getChampionshipConfiguration().getOpenligaLeagueSeason(),
                roundIndex + 1);
        try {
            OLDBMatch[] oldbMatches = matches.map(t -> t).orElseThrow();

            if (oldbMatches == null || oldbMatches.length == 0) {
                LOG.error(toErrorMessage(roundIndex, season));
                return;
            }

            if (roundUnderWork.getOpenligaid() == null) {
                roundUnderWork.setOpenligaid(Long.valueOf(oldbMatches[0].getGroup().getGroupID()));
            } else {
                long openligaGroupid = Long.valueOf(oldbMatches[0].getGroup().getGroupID());
                if (openligaGroupid != roundUnderWork.getOpenligaid()) {
                    String error = String.format(
                            "Openligadb groupId=[%d] and the stored groupId of betoffice GameList [%d] are different.",
                            openligaGroupid, roundUnderWork.getOpenligaid());
                    LOG.error(error);
                    throw new IllegalStateException(error);
                }
            }

            locationSynchronize.sync(oldbMatches);
            playerSynchronize.sync(oldbMatches);

            for (OLDBMatch match : oldbMatches) {
                TeamEntity boHomeTeam = findBoTeam(match.getTeam1().getTeamId(), match.getTeam1().getTeamName());
                TeamEntity boGuestTeam = findBoTeam(match.getTeam2().getTeamId(), match.getTeam2().getTeamName());

                // Logo aus OpenLigaDB nur übernehmen, wenn wir nicht bereits eins vergeben haben!
                // Das gleiche für shortName und xshortName.
                // Es könnte sein, dass die Daten in OpenLigaDB unvollständig sind. Dann würden wir uns ggf. wichtige Informationen überschreiben.
                if (StringUtils.isBlank(boHomeTeam.getLogo())) {
                    boHomeTeam.setLogo(match.getTeam1().getTeamIconUrl());
                }
                if (StringUtils.isBlank(boGuestTeam.getLogo())) {
                    boGuestTeam.setLogo(match.getTeam2().getTeamIconUrl());
                }
                if (StringUtils.isBlank(boHomeTeam.getShortName())) {
                    boHomeTeam.setShortName(match.getTeam1().getShortName());
                }
                if (StringUtils.isBlank(boGuestTeam.getShortName())) {
                    boGuestTeam.setShortName(match.getTeam2().getShortName());
                }
                if (StringUtils.isBlank(boHomeTeam.getXshortName())) {
                    boHomeTeam.setXshortName(match.getTeam1().getShortName());
                }
                if (StringUtils.isBlank(boGuestTeam.getXshortName())) {
                    boGuestTeam.setXshortName(match.getTeam2().getShortName());
                }

                Optional<GameEntity> boMatch = matchDao.find(roundUnderWork, boHomeTeam, boGuestTeam);
                if (boMatch.isEmpty()) {
                    boMatch = matchDao.findByOpenligadbId(match.getMatchID());
                    if (boMatch.isPresent()) {
                        LOG.warn(
                                "Found a match with the same openligadb id=[{}] but different teams. This is not allowed. Please check the data in openligadb.",
                                match.getMatchID());

                        // TODO ACHTUNG: Wenn sich die Mannschaften geändert haben, wird das hier nich aktualisiert!!!
                    }
                }

                GameEntity matchUnderWork = boMatch
                        .map(m -> updateMatch(match, m))
                        .orElseGet(() -> {
                            final var groupx = findGroup(season, roundUnderWork, boHomeTeam, boGuestTeam);
                            return createMatch(
                                    groupx,
                                    roundUnderWork,
                                    match,
                                    boHomeTeam,
                                    boGuestTeam);
                        });

                if (match.getLocation() != null) {
                    Optional<LocationEntity> boLocation = locationDao.findByOpenligaid(match.getLocation().getLocationID());

                    if (boLocation.isPresent()) {
                        matchUnderWork.setLocation(boLocation.get());
                    } else {
                        LocationEntity unknwonLocation = locationDao.findById(LocationEntity.UNKNOWN_LOCATION_ID);
                        matchUnderWork.setLocation(unknwonLocation);
                    }
                } else {
                    LocationEntity unknwonLocation = locationDao.findById(LocationEntity.UNKNOWN_LOCATION_ID);
                    matchUnderWork.setLocation(unknwonLocation);
                }

                // TODO Vor Update alle Tore entfernen und neu anlagen? Persist or Update?
                goalDao.deleteAll(matchUnderWork);

                boMatch.ifPresentOrElse(matchDao::update, () -> matchDao.persist(matchUnderWork));
                if (boMatch.isPresent()) {
                    matchDao.update(matchUnderWork);
                } else {
                    matchDao.persist(matchUnderWork);
                }

                for (OLDBGoal goal : match.getGoals()) {
                    Optional<GoalEntity> boGoal = goalDao.findByOpenligaid(goal.getGoalID());
                    Optional<PlayerEntity> boPlayer = playerDao.findByOpenligaid(goal.getGoalGetterID());

                    if (boPlayer.isEmpty()) {
                        LOG.warn(MARKER,
                                "Spieler zu einem Tor nicht gefunden. Das Tor wird nicht abgespeichert. Spiel: "
                                        + match.getMatchDateTimeUTC()
                                        + " / "
                                        + match.getTeam1().getShortName()
                                        + ":"
                                        + match.getTeam2().getShortName());
                    } else {
                        GoalEntity goalUnderWork = null;
                        if (boGoal.isPresent()) {
                            goalUnderWork = GoalBuilder.update(goal, boGoal.get());
                            goalUnderWork.setPlayer(boPlayer.get());
                            goalDao.persist(goalUnderWork);
                        } else {
                            if (goal.getMatchMinute() == null) {
                                LOG.warn(MARKER,
                                        "Die Spielminute ist gleich 'null'. Das Tor wird trotzdem gespeichert: "
                                                + match.getMatchDateTimeUTC()
                                                + " / "
                                                + match.getTeam1().getShortName()
                                                + ":"
                                                + match.getTeam2().getShortName());
                            }
                            goalUnderWork = GoalBuilder.build(goal);
                            goalUnderWork.setGame(matchUnderWork);
                            matchUnderWork.addGoal(goalUnderWork);
                            goalUnderWork.setPlayer(boPlayer.get());
                            goalDao.update(goalUnderWork);
                        }
                    }
                }

                matchDao.update(matchUnderWork);
            }

        } catch (Exception ex) {
            LOG.error(toErrorMessage(roundIndex, season), ex);
            return;
        }

        LocalDate bestRoundDate = roundUnderWork.findBestRoundDate();
        roundUnderWork.setDateTime(bestRoundDate.atTime(0, 0).atZone(dateTimeProvider.defaultZoneId()));
        roundDao.update(roundUnderWork);
    }

    public GroupEntity findGroup(SeasonEntity season, GameListEntity round, TeamEntity homeTeam, TeamEntity guestTeam) {
        //
        // --------------------------------------------------------------------
        // TODO This works only with a single group per season.
        // --------------------------------------------------------------------
        // 
        // In OpenLigaDB entspricht die 'group' einem Spieltag. Die 'groupOrderID' dem Index des Spieltags in betoffice.
        //
        // D.h. für Weltmeisterschaften oder Europameisterschaften gibt es kein Konstrukt für eine Gruppe (z.B. Gruppe A).
        // Diese Informationen müssten ggf. händisch hinzugefügt werden.
        // https://www.openligadb.de/api/getmatchdata/uefa-em-2020/2020/1
        // Liefert eine Liste mit allen Spielen der Vorrunde.
        //
        GroupEntity someGroup = null;

        switch (season.getMode()) {
        case SeasonType.LEAGUE:
            // Liga Meisterschaft besteht i.d.R immer nur aus einer Liga. Z.B. die 1. Bundesliga.
            someGroup = season.getGroups().stream().findFirst().orElseThrow();
            break;
        case SeasonType.EC:
        case SeasonType.WC:
            if (round.getGroup().getGroupType().getType().equals(GroupTypeEnum.PRELIMINARY_ROUND)) {
                // Vorrunde
                final Set<GroupEntity> groups = season.getGroups();
                for (GroupEntity group : groups) {
                    boolean homeTeamFound = group.getTeams().stream().anyMatch(t -> t.getId() == homeTeam.getId());
                    boolean guestTeamFound = group.getTeams().stream().anyMatch(t -> t.getId() == guestTeam.getId());
                    if (homeTeamFound && guestTeamFound) {
                        someGroup = group;
                        break;
                    }
                }
            } else {
                // KO Runde
                return round.getGroup();
            }
            break;
        default:
            throw new IllegalStateException("Unsupported championship mode: " + season.getMode());
        }

        return someGroup;
    }

    private String toErrorMessage(int roundIndex, SeasonEntity season) {
        return String.format(
                "Aborting the update process! "
                        + "No matches found for LeagueShortcut=[%s], LeagueSeason=[%s], groupOrderId=[%d]",
                season.getChampionshipConfiguration().getOpenligaLeagueShortcut(),
                season.getChampionshipConfiguration().getOpenligaLeagueSeason(),
                roundIndex + 1);
    }

    private GameEntity updateMatch(OLDBMatch match, GameEntity matchUnderWork) {
        if (matchUnderWork.getOpenligaid() == null) {
            matchUnderWork.setOpenligaid(Long.valueOf(match.getMatchID()));
        } else if (matchUnderWork.getOpenligaid() != match.getMatchID().longValue()) {
            String error = String.format(
                    "Openligadb matchId=[%d] and stored matchId of betoffice game [%d] are different. %s : %s",
                    match.getMatchID(),
                    matchUnderWork.getOpenligaid(),
                    matchUnderWork.getHomeTeam().getName(),
                    matchUnderWork.getGuestTeam().getName());
            LOG.info(error);
            matchUnderWork.setOpenligaid(Long.valueOf(match.getMatchID()));
        }
        openligadbToBetofficeBuilder.updateGameDate(matchUnderWork, match);
        openligadbToBetofficeBuilder.updateGameResult(matchUnderWork, match);
        return matchUnderWork;
    }

    private GameEntity createMatch(GroupEntity bundesliga, GameListEntity roundUnderWork,
            OLDBMatch match, TeamEntity boHomeTeam, TeamEntity boGuestTeam) {

        GameEntity newMatch = openligadbToBetofficeBuilder.buildGame(match, boHomeTeam, boGuestTeam);
        newMatch.setGroup(bundesliga);
        newMatch.setOpenligaid(Long.valueOf(match.getMatchID()));
        GroupTypeEnum type = roundUnderWork.getGroup().getGroupType().getType();
        newMatch.setKo(type.isKnockout());

        matchDao.persist(newMatch);
        roundUnderWork.addGame(newMatch);
        openligadbToBetofficeBuilder.updateGameResult(newMatch, match);
        return newMatch;
    }

    private GameListEntity createRound(SeasonEntity season, GroupEntity group) {
        GameListEntity newRound = new GameListEntity();
        newRound.setGroup(group);
        newRound.setSeason(season);
        newRound.setDateTime(dateTimeProvider.currentDateTime()); // Placeholder. Will be set later...
        season.addGameList(newRound);
        roundDao.persist(newRound);
        return newRound;
    }

    private TeamEntity findBoTeam(long openligaTeamId, String teamName) {
        Optional<TeamEntity> team = teamDao.findByOpenligaid(openligaTeamId);
        if (team.isPresent()) {
            return team.get();
        }

        LOG.warn(String.format(
                "I did not a find a betoffice team [%s] with the openligadb team id [%d].",
                teamName, openligaTeamId));

        team = teamDao.findByName(teamName);
        if (team.isPresent()) {
            TeamEntity t = team.get();
            t.setOpenligaid(openligaTeamId);
            LOG.info(String.format("Updated team [%s] with openligadb id [%d]", teamName, openligaTeamId));
            return t;
        }

        LOG.warn(String.format("Unable to betoffice team with name [%s]", teamName));

        Optional<TeamEntity> aliasTeam = teamAliasDao.findByAliasName(teamName);
        if (aliasTeam.isPresent()) {
            TeamEntity t = aliasTeam.get();
            t.setOpenligaid(openligaTeamId);
            LOG.info(String.format("Updated team [%s] with openligadb id [%d]", teamName, openligaTeamId));
            return t;
        }

        Optional<TeamEntity> unknownTeam = teamDao.findByName(TeamEntity.NOCH_NICHT_VERFUEGBAR);
        if (unknownTeam.isPresent()) {
            TeamEntity t = unknownTeam.get();
            LOG.info(String.format("Currently the match team is not known. So we take as replacement [%s].",
                    t.getName()));
            return t;
        }

        throw new IllegalArgumentException(
                String.format("Unable to find team [%s] with openligadb id [%d]", teamName, openligaTeamId));
    }

}
