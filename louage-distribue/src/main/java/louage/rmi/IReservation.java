package louage.rmi;

import louage.model.Trajet;

import java.rmi.Remote;
import java.rmi.RemoteException;
import java.util.List;

public interface IReservation extends Remote {

    List<Trajet> rechercherTrajets() throws RemoteException;

    int placesLibres(int trajetId) throws RemoteException;

    
    int reserverPlace(int trajetId, String passager) throws RemoteException;

    
    boolean annulerReservation(int reservationId) throws RemoteException;
}
